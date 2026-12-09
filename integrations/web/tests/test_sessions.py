"""Gallery snapshot integrity, without a second implementation of UI behavior."""

import unittest
from preview.fixtures import sample_sessions
from preview.gallery import examples


class FixtureTest(unittest.TestCase):
    def test_samples_contain_complete_historical_content_and_independent_statuses(self):
        samples = sample_sessions()
        self.assertEqual([session.status for session in samples[:4]], ["Idle", "Running", "Running", "Needs attention"])
        implementation = samples[1].implementation
        diffs = implementation["steps"][0]["whole"]["diffs"]
        self.assertEqual(len(diffs), 2)
        self.assertTrue(all(diff["hunk_explanations"] for diff in diffs))
        self.assertIn("def matches", diffs[0]["after"])
        gallery = examples()
        self.assertEqual([item['id'] for item in gallery], [sample.id for sample in samples])
        self.assertEqual(gallery[1]['implementation'], implementation)
        gallery[0]["messages"].clear()
        self.assertTrue(samples[0].messages)

    def test_long_slop_history_and_sane_stages_are_independent_samples(self):
        samples = {session.id: session for session in sample_sessions()}
        slop = samples["slop-long"]
        self.assertEqual(slop.mode, "slop")
        self.assertEqual(sum(record["role"] == "user" for record in slop.messages), 40)
        self.assertEqual(sum(record["role"] == "activity" for record in slop.messages), 40)
        self.assertEqual(len({record["id"] for record in slop.messages}), len(slop.messages))
        self.assertTrue(any("compaction" in record for record in slop.messages))
        self.assertIsNotNone(samples["sane-planning"].implementation_plan)
        self.assertIsNone(samples["sane-planning"].implementation)
        validation = samples["sane-validation"].implementation["steps"][0]
        self.assertFalse(validation["whole"]["complete"])
        self.assertFalse(validation["validation"]["complete"])
        self.assertTrue(all(part["finalized"] for part in validation["substeps"]))
        self.assertTrue(samples["sane-review"].review)
        self.assertTrue(samples["sane-review"].implementation["proposed_rework"])
        corrections = samples["sane-corrections"]
        self.assertEqual(corrections.implementation["version_count"], len(corrections.versions) + 1)
        self.assertIn("max(0, limit)", corrections.implementation["steps"][0]["substeps"][0]["diffs"][0]["after"])
        self.assertNotIn("max(0, limit)", corrections.versions[0]["steps"][0]["substeps"][0]["diffs"][0]["after"])
        diff = corrections.implementation["steps"][0]["substeps"][0]["diffs"][0]
        self.assertEqual(len(diff["hunk_explanations"]), 2)
        self.assertIn("Clamp negative limits", diff["hunk_explanations"][1])
        self.assertEqual(samples["sane-interrupted"].implementation["status"], "interrupted")
        self.assertEqual(samples["sane-interrupted"].implementation["error"], "")
        self.assertTrue(all(step["whole"]["reviewed"] for step in samples["sane-completed"].implementation["steps"]))
        final_test = samples["sane-completed"].implementation["steps"][1]["substeps"][0]["diffs"][0]["after"]
        self.assertIn("def test_limit", final_test)
        self.assertIn("def test_negative_limit", final_test)
