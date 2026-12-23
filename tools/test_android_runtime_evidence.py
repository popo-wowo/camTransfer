import json
import unittest

from android_runtime_evidence import analyze, BARRIERS, ITEM


def entry(event, owner, fields="", state="CONNECTING"):
    return (f"2026-12-23 09:00:00.001 [CameraRuntime] event={event} sessionID=private-id generation=2 "
            f"executionState={state} owner={owner} {fields}").strip()


def trace(n=1):
    rows = [entry("CONNECTION_BARRIER_COMPLETED", "CONNECTION_ORCHESTRATOR",
                  f"commandType={stage} outcome=SUCCESS") for stage in BARRIERS]
    rows += [entry("CATALOG_QUERY_STARTED", "CATALOG_RUNTIME", "queryID=a", "CATALOG_LOADING"),
             entry("CATALOG_RESOLVED", "CATALOG_RUNTIME", f"queryID=a acceptedCount={n} outcome=SUCCESS", "CATALOG_LOADING"),
             entry("CATALOG_INSTALLED", "CATALOG_RUNTIME", f"queryID=a acceptedCount={n} catalogID=b outcome=SUCCESS", "CATALOG_LOADING"),
             entry("RUNTIME_EXECUTION_TRANSITION", "RUNTIME", "catalogID=b outcome=SUCCESS", "GALLERY_READY")]
    return rows


def download():
    return [entry(event, owner, "batchID=batch transferID=file bytes=12 outcome=SUCCESS", "DOWNLOADING")
            for event, owner in ITEM]


def parse(rows):
    return analyze("\n".join(rows))[0]


class EvidenceTest(unittest.TestCase):
    def test_one_item_and_redaction(self):
        result = parse(trace() + download())
        self.assertEqual(1, result["gallery_ready_observations"][0]["objects"])
        self.assertEqual(12, result["completed_items"][0]["bytes"])
        self.assertNotIn("private-id", json.dumps(result))

    def test_install_alone_and_empty_catalog(self):
        self.assertEqual([], parse(trace()[:-1])["gallery_ready_observations"])
        self.assertEqual(0, parse(trace(0))["gallery_ready_observations"][0]["objects"])

    def test_no_cross_session_or_cross_catalog(self):
        for old, new in (("private-id", "other"), ("generation=2", "generation=3"),
                         ("catalogID=b", "catalogID=c"), ("SUCCESS", "FAILED")):
            rows = trace()
            rows[-1] = rows[-1].replace(old, new)
            self.assertFalse(parse(rows)["gallery_ready_observations"])
        for old, new in (("queryID=a", "queryID=c"), ("acceptedCount=1", "acceptedCount=2")):
            rows = trace()
            rows[-2] = rows[-2].replace(old, new)
            self.assertFalse(parse(rows)["gallery_ready_observations"])

    def test_missing_or_reversed_barriers_and_wrong_owner(self):
        rows = trace()
        for bad in (rows[1:], rows[1:2]+rows[:1]+rows[2:],
                    [rows[0].replace("CONNECTION_ORCHESTRATOR", "PROTOCOL_ENGINE")] + rows[1:]):
            self.assertFalse(parse(bad)["gallery_ready_observations"])

    def test_loss_prevents_late_publication(self):
        rows = trace()
        rows.insert(-1, entry("TRANSPORT_LOST", "RUNTIME"))
        self.assertFalse(parse(rows)["gallery_ready_observations"])

    def test_readback_alone_and_reordered_or_unrelated_events(self):
        items = download()
        self.assertFalse(parse(trace()+items[:-1])["completed_items"])
        self.assertFalse(parse(trace()+items[::-1])["completed_items"])
        for old, new in (("bytes=12", "bytes=13"), ("file", "another"), ("batchID=batch", "batchID=x"),
                         ("generation=2", "generation=3"), ("DOWNLOADING", "RECOVERING")):
            rows = items.copy()
            rows[2] = rows[2].replace(old, new)
            self.assertFalse(parse(trace()+rows)["completed_items"])

    def test_quick_download_does_not_imply_gallery(self):
        result = parse(trace()[:-4] + download())
        self.assertFalse(result["gallery_ready_observations"])
        self.assertEqual(1, len(result["completed_items"]))
