// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.AtomicFile;
import android.util.Size;
import android.util.SizeF;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import org.json.JSONException;

/** Foreground Android endpoint for the guest capture service's camera streams. */
final class CameraLink implements Closeable {
    static final int REQUEST = 71;
    private final Activity activity;
    private final HandlerThread thread = new HandlerThread("camera-frames");
    private final Handler handler;
    private final HandlerThread socketThread = new HandlerThread("camera-socket");
    private final Handler sender;
    private final File path;
    private LocalSocket bound;
    private LocalServerSocket listener;
    private volatile LocalSocket current;
    private volatile boolean closed;
    private CameraDevice camera;
    private ImageReader reader;
    private ImageReader stillReader;
    private CameraCaptureSession session;
    private boolean front;
    private Integer cameraRotation;
    private boolean previewShot;
    private int copyRotation;

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        path = new File(activity.getFilesDir(), "camera.sock");
        path.delete();
        bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
        bound.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
        listener = new LocalServerSocket(bound.getFileDescriptor());
        thread.start();
        handler = new Handler(thread.getLooper());
        socketThread.start();
        sender = new Handler(socketThread.getLooper());
        handler.post(this::publishCapabilities);
        new Thread(this::serve, "camera-link").start();
    }

    private void serve() {
        while (!closed) {
            try (LocalSocket peer = listener.accept()) {
                if (peer.getPeerCredentials().getUid() != android.os.Process.myUid()) continue;
                int mode = peer.getInputStream().read();
                if (mode != 5 && mode != 7) continue;
                front = mode == 7;
                current = peer;
                activity.runOnUiThread(() -> {
                    if (closed || current != peer) return;
                    if (activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                        handler.post(() -> open(peer));
                    else activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST);
                });
                try {
                    while (peer.getInputStream().read() == 1)
                        handler.post(() -> captureStill(peer));
                } finally {
                    current = null;
                    handler.post(this::releaseCamera);
                }
            } catch (IOException e) {
                if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
            }
        }
    }

    void permissionResult(boolean allowed) {
        LocalSocket peer = current;
        if (peer == null) return;
        if (allowed) handler.post(() -> {
            publishCapabilities();
            open(peer);
        }); else disconnect(peer);
    }

    private void open(LocalSocket peer) {
        if (closed || current != peer) return;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        try {
            int facing = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                if (!Integer.valueOf(facing).equals(info.get(CameraCharacteristics.LENS_FACING))) continue;
                Size[] sizes = yuvSizes(info);
                if (sizes == null || stillSize(info, sizes) == null) continue;
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                manager.openCamera(id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice device) {
                        if (current != peer || closed) { device.close(); return; }
                        camera = device;
                        cameraRotation = rotation;
                        copyRotation = softwareRotation;
                        startPreview(peer, sizes, info);
                    }
                    @Override public void onDisconnected(CameraDevice device) { device.close(); disconnect(peer); }
                    @Override public void onError(CameraDevice device, int error) { device.close(); disconnect(peer); }
                }, handler);
                return;
            }
        } catch (CameraAccessException | SecurityException e) {
            Log.w("iDroidCamera", "Cannot open requested camera", e);
        }
        disconnect(peer);
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    private Size previewSize(Size[] sizes) {
        android.graphics.Point screen = new android.graphics.Point();
        activity.getWindowManager().getDefaultDisplay().getRealSize(screen);
        // Camera2 PREVIEW is bounded by the display and 1080p when paired with maximum YUV.
        return selectSize(sizes, Math.min(1920, Math.max(screen.x, screen.y)),
                          Math.min(1080, Math.min(screen.x, screen.y)));
    }

    private Size stillSize(CameraCharacteristics info, Size[] sizes) {
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps)
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
                    return selectSize(sizes, 4096, 3072);
        }
        return previewSize(sizes);
    }

    // Prefer pixels that survive the guest sensor's 4:3 crop within the stream's budget.
    static Size selectSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestUsable = 0, bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long area = (long) w * h;
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long usable = Math.min(longSide, shortSide * 4 / 3) * Math.min(shortSide, longSide * 3 / 4);
            if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                best = size;
                bestUsable = usable;
                bestArea = area;
            }
        }
        return best;
    }

    private void publishCapabilities() {
        try {
            CameraManager manager = activity.getSystemService(CameraManager.class);
            JSONObject lenses = new JSONObject();
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                Integer facing = info.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT &&
                                      facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
                String name = facing == CameraCharacteristics.LENS_FACING_FRONT ? "Front Camera" : "Back Camera";
                if (lenses.has(name)) continue;
                Size[] sizes = yuvSizes(info);
                if (sizes == null) continue;
                Size still = stillSize(info, sizes);
                if (still == null) continue;
                JSONObject lens = new JSONObject();
                lens.put("width", still.getWidth()).put("height", still.getHeight());
                float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                if (physical != null && pixels != null)
                    lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
                if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
                if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
                Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                if (focus != null) lens.put("hasAutoFocus", focus > 0);
                lenses.put(name, lens);
            }
            AtomicFile file = new AtomicFile(new File(activity.getFilesDir(), "camera-capabilities.json"));
            FileOutputStream output = file.startWrite();
            try {
                output.write(lenses.toString().getBytes(StandardCharsets.UTF_8));
                file.finishWrite(output);
            } catch (IOException e) {
                file.failWrite(output);
                throw e;
            }
        } catch (CameraAccessException | IOException | JSONException | SecurityException e) {
            Log.w("iDroidCamera", "Cannot export Camera2 capabilities", e);
        }
    }

    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
        if (modes == null) return null;
        int wanted = degrees == 90 ? CaptureRequest.SCALER_ROTATE_AND_CROP_90
                : degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180 : CaptureRequest.SCALER_ROTATE_AND_CROP_270;
        for (int mode : modes) if (mode == wanted) return mode;
        return CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        builder.addTarget(target);
        return builder.build();
    }

    private void startPreview(LocalSocket peer, Size[] sizes, CameraCharacteristics info) {
        try {
            OutputStream out = peer.getOutputStream();
            Size still = stillSize(info, sizes);
            Size preview = previewSize(sizes);
            if (preview == null) preview = still;
            previewShot = false;
            reader = makeReader(peer, out, preview, 0);
            if (!still.equals(preview))
                stillReader = makeReader(peer, out, still, 1);
            try { configureSession(peer); }
            catch (IllegalArgumentException e) { retryPreviewOnly(peer); }
        } catch (IOException | CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Preview configuration failed", e);
            disconnect(peer);
        }
    }

    private void configureSession(LocalSocket peer) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (current != peer || closed) { configured.close(); return; }
                session = configured;
                try {
                    ImageReader still = stillReader != null ? stillReader : reader;
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    for (ImageReader src : new ImageReader[]{reader, still})
                        dimensions.putInt(swap ? src.getHeight() : src.getWidth()).putInt(swap ? src.getWidth() : src.getHeight());
                    peer.getOutputStream().write(dimensions.array());
                    Log.i("iDroidCamera", "Camera2 " + camera.getId() + " preview " + reader.getWidth() + "x" +
                          reader.getHeight() + " still " + still.getWidth() + "x" + still.getHeight() + " copy rotation " + copyRotation);
                    configured.setRepeatingRequest(preview, null, handler);
                } catch (IOException | CameraAccessException | IllegalStateException e) { disconnect(peer); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (current != peer || closed) return;
                try { retryPreviewOnly(peer); }
                catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { disconnect(peer); }
            }
        }, handler);
    }

    private void retryPreviewOnly(LocalSocket peer) throws CameraAccessException {
        if (stillReader == null) { disconnect(peer); return; }
        stillReader.close();
        stillReader = null;
        configureSession(peer);
    }

    private ImageReader makeReader(LocalSocket peer, OutputStream out, Size size, int tag) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        int payload = 1 + Long.BYTES;
        byte[] frame = new byte[payload + width * height * 3 / 2];
        byte[] row = new byte[width];
        frame[0] = (byte) tag;
        ByteBuffer header = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3);
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private boolean sending;

            @Override public void onImageAvailable(ImageReader source) {
                if (current != peer || (source != reader && source != stillReader)) return;
                if (sending && tag == 1) return;
                try (Image image = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage()) {
                    // Always drain preview buffers, even while the guest is busy consuming the last frame.
                    if (image == null || sending) return;
                    header.putLong(1, image.getTimestamp());
                    Image.Plane[] planes = image.getPlanes();
                    copyPlane(planes[0], frame, payload, width, height, 1, row, rotation);
                    copyPlane(planes[1], frame, payload + width * height, width / 2, height / 2, 2, row, rotation);
                    copyPlane(planes[2], frame, payload + width * height + 1, width / 2, height / 2, 2, row, rotation);
                    if (tag == 0) {
                        frame[0] = (byte) (previewShot ? 1 : 0);
                        previewShot = false;
                    }
                }
                sending = true;
                sender.post(() -> {
                    try { out.write(frame); }
                    catch (IOException e) { disconnect(peer); }
                    handler.post(() -> {
                        sending = false;
                        if (tag == 1) onImageAvailable(source);
                    });
                });
            }
        }, handler);
        return images;
    }

    private void captureStill(LocalSocket peer) {
        if (current != peer || session == null) return;
        if (stillReader == null) { previewShot = true; return; }
        try {
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface());
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    disconnect(peer);
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) { disconnect(peer); }
    }

    private static void copyPlane(Image.Plane plane, byte[] frame, int offset, int width,
                                  int height, int step, byte[] rowBuffer, int rotation) {
        ByteBuffer data = plane.getBuffer();
        int first = data.position(), stride = plane.getPixelStride();
        int rowStep = width * step, columnStep = step;
        switch (rotation) {
            case 90:
                offset += (height - 1) * step;
                rowStep = -step;
                columnStep = height * step;
                break;
            case 180:
                offset += (width * height - 1) * step;
                rowStep = -width * step;
                columnStep = -step;
                break;
            case 270:
                offset += (width - 1) * height * step;
                rowStep = step;
                columnStep = -height * step;
                break;
        }
        for (int y = 0; y < height; y++) {
            int row = first + y * plane.getRowStride();
            data.position(row);
            if (rotation == 0 && step == 1 && stride == 1) {
                data.get(frame, offset, width);
            } else if ((width - 1) * stride < rowBuffer.length) {
                data.get(rowBuffer, 0, (width - 1) * stride + 1);
                for (int x = 0; x < width; x++) frame[offset + columnStep * x] = rowBuffer[stride * x];
            } else {
                for (int x = 0; x < width; x++) frame[offset + columnStep * x] = data.get(row + stride * x);
            }
            offset += rowStep;
        }
    }

    private void releaseCamera() {
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    @Override public void close() {
        closed = true;
        LocalSocket peer = current;
        if (peer != null) disconnect(peer);
        try { listener.close(); } catch (IOException ignored) {}
        try { bound.close(); } catch (IOException ignored) {}
        path.delete();
        handler.post(this::releaseCamera);
        thread.quitSafely();
        socketThread.quitSafely();
    }
}
