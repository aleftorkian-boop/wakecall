package main

import "testing"

func TestSplitMerge(t *testing.T) {
	txt, u := splitUpdate("Done — moved it.\n\nWAKECALL-UPDATE\n{\"plan\":\"17:00-17:45 x\",\"add_calls\":[{\"in_min\":30,\"why\":\"Spar: Pituitary\",\"asked\":true}]}")
	if txt != "Done — moved it." || u == nil || u["plan"] != "17:00-17:45 x" {
		t.Fatalf("split: %q %v", txt, u)
	}
	_, old := splitUpdate("WAKECALL-UPDATE\n{\"add_calls\":[{\"in_min\":5}],\"quiet_until\":\"2026-12-15 08:00\"}")
	m := mergeUpdates(old, u)
	if len(m["add_calls"].([]any)) != 2 || m["quiet_until"] == nil || m["plan"] == nil {
		t.Fatalf("merge: %v", m)
	}
	if _, u2 := splitUpdate("no change here"); u2 != nil {
		t.Fatal("false positive")
	}
	if pageID("https://app.notion.com/p/431a96d12e2e81319093e84dcb6c4f39") != "431a96d1-2e2e-8131-9093-e84dcb6c4f39" {
		t.Fatal("page id")
	}
}
