// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
)

// A device tree of one node: its name.
func tinyTree() []byte {
	b := u32(1)
	b = append(b, u32(0)...)
	name := make([]byte, 32)
	copy(name, "name")
	b = append(b, name...)
	b = append(b, u32(12)...)
	return append(b, []byte("device-tree\x00")...)
}

func TestRefreshRegistry(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, registryDir)
	tree := filepath.Join(t.TempDir(), "DeviceTree.d27ap.im4p")
	if err := os.WriteFile(tree, tinyTree(), 0o644); err != nil {
		t.Fatal(err)
	}

	// A root without a device tree or an existing registry cannot be refreshed.
	if _, err := refreshRegistry(root, ""); err == nil {
		t.Fatal("refresh without a device tree succeeded")
	}

	// A root made before the stamp: made again from the tree given, which it keeps.
	if made, err := refreshRegistry(root, tree); err != nil || !made {
		t.Fatalf("first refresh: made %v, err %v", made, err)
	}
	for _, f := range []string{registryFile, registryStamp, registryTree} {
		if _, err := os.Stat(filepath.Join(dir, f)); err != nil {
			t.Fatalf("%s: %v", f, err)
		}
	}

	// Up to date: nothing to do.
	if made, err := refreshRegistry(root, ""); err != nil || made {
		t.Fatalf("second refresh: made %v, err %v", made, err)
	}

	// An older version's: made again from the kept tree.
	if err := os.WriteFile(filepath.Join(dir, registryStamp), []byte("0\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if made, err := refreshRegistry(root, ""); err != nil || !made {
		t.Fatalf("stale refresh: made %v, err %v", made, err)
	}
	if b, _ := os.ReadFile(filepath.Join(dir, registryStamp)); string(b) != registryVersion {
		t.Fatalf("stamp %q", b)
	}
}

func TestRefreshWithTruncatedRetainedTree(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, registryDir)
	tree := filepath.Join(t.TempDir(), "DeviceTree.d27ap.im4p")
	original := tinyTree()
	if err := os.WriteFile(tree, original, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := installRegistry(root, tree); err != nil {
		t.Fatal(err)
	}
	stamp := filepath.Join(dir, registryStamp)
	if err := os.WriteFile(stamp, []byte("2\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	kept := filepath.Join(dir, registryTree)
	if err := os.WriteFile(kept, original[:10], 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := refreshRegistry(root, ""); err == nil {
		t.Fatal("refresh accepted a truncated retained tree")
	}
	if b, err := os.ReadFile(stamp); err != nil || string(b) != "2\n" {
		t.Fatalf("failed refresh changed the stamp: %q, %v", b, err)
	}
	if made, err := refreshRegistry(root, tree); !made || err != nil {
		t.Fatalf("fallback refresh: made %v, err %v", made, err)
	}
	if b, err := os.ReadFile(kept); err != nil || !bytes.Equal(b, original) {
		t.Fatalf("retained tree was not repaired: %v", err)
	}
	if b, err := os.ReadFile(stamp); err != nil || string(b) != registryVersion {
		t.Fatalf("stamp after fallback: %q, %v", b, err)
	}
}

func TestMigrateLegacyBatteryRegistry(t *testing.T) {
	for _, tc := range []struct {
		name, stamp string
		hasBattery  bool
	}{
		{name: "local IPSW without a version"},
		{name: "version 2 without a retained tree", stamp: "2\n", hasBattery: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			root := t.TempDir()
			dir := filepath.Join(root, registryDir)
			if err := os.MkdirAll(dir, 0o755); err != nil {
				t.Fatal(err)
			}
			dt, err := parseDT(tinyTree())
			if err != nil {
				t.Fatal(err)
			}
			legacy := buildRegistry(dt, false)
			platform := legacy.children[0]
			var batteryID uint64
			for i, service := range platform.children {
				if service.class != "AppleSmartBattery" {
					continue
				}
				if tc.hasBattery {
					batteryID = service.id
					service.props.set("Serial", vStr("legacy-serial"))
				} else {
					platform.children = append(platform.children[:i], platform.children[i+1:]...)
				}
				break
			}
			path := filepath.Join(dir, registryFile)
			if err := os.WriteFile(path, serializeRegistry(nodeValue(legacy)), 0o644); err != nil {
				t.Fatal(err)
			}
			if tc.stamp != "" {
				if err := os.WriteFile(filepath.Join(dir, registryStamp), []byte(tc.stamp), 0o644); err != nil {
					t.Fatal(err)
				}
			}
			if made, err := refreshRegistry(root, ""); err != nil || !made {
				t.Fatalf("migration: made %v, err %v", made, err)
			}

			b, err := os.ReadFile(path)
			if err != nil {
				t.Fatal(err)
			}
			r := registryReader{data: b[4:]}
			migrated, err := r.value(0)
			if err != nil {
				t.Fatal(err)
			}
			_, children, _ := registryNodes(migrated)
			if !bytes.Equal(serializeRegistry(children[1]), serializeRegistry(nodeValue(legacy.children[1]))) {
				t.Fatal("migration changed the device tree")
			}
			_, services, _ := registryNodes(children[0])
			found := 0
			for _, service := range services {
				node, _, _ := registryNodes(service)
				class, _ := node.get("class")
				if class != vStr("AppleSmartBattery") {
					continue
				}
				found++
				id, _ := node.get("id")
				props, _ := node.get("props")
				serial, _ := props.(vDict).get("Serial")
				if serial != vStr("IDROIDBATTERY001") || (tc.hasBattery && id != vNum(batteryID)) {
					t.Fatalf("unexpected battery identity: id %v, serial %v", id, serial)
				}
			}
			if found != 1 {
				t.Fatalf("found %d battery services", found)
			}
			if made, err := refreshRegistry(root, ""); err != nil || made {
				t.Fatalf("second refresh: made %v, err %v", made, err)
			}
		})
	}
}
