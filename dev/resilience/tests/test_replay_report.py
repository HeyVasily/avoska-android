"""Host coverage for replay deletion, corpus retention and issue deduplication."""

import json
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import replay
import report
import run
import scale
import scenario

FIXTURES = Path(__file__).resolve().parent / "fixtures"
REPO = "example/project"
ISSUES = f"repos/{REPO}/issues"


def full_trace(seed):
    generated = scenario.generate(seed, 3)
    steps = {(r, i) for r, row in enumerate(generated["plan"][:2], 1) for i in range(len(row["burst"]))}
    return replay.initial_trace(seed, 3, 2, steps)


class ReplayTest(unittest.TestCase):
    def test_in_place_trace_is_rejected_before_removing_evidence(self):
        with tempfile.TemporaryDirectory() as output:
            root = Path(output)
            artifact = root / ".build/resilience/replay-plan.json"
            artifact.parent.mkdir(parents=True)
            artifact.write_text("saved evidence", encoding="utf-8")
            alias = root / "alias.json"
            alias.symlink_to(artifact)
            launcher = root / "dev/resilience.sh"
            launcher.parent.mkdir()
            shutil.copyfile(Path(run.__file__).resolve().parents[1] / "resilience.sh", launcher)
            code, _ = run.waits.run(["bash", str(launcher), "--trace", str(alias)], timeout=5)
            self.assertEqual(code, 2)
            self.assertEqual(artifact.read_text(), "saved evidence")

    def test_round_prefix_retains_the_original_file_ids(self):
        trace = full_trace(7)
        plan = replay.plan_for(trace)
        original = scenario.generate(7, 3)
        self.assertEqual(len(plan["plan"]), 2)
        self.assertEqual(plan["storage"], original["storage"])
        for row, expected in zip(plan["plan"], original["plan"]):
            self.assertEqual(row["kickoff"], expected["kickoff"])
            self.assertEqual(row["burst"], [dict(step, replay_index=i) for i, step in enumerate(expected["burst"])])

    def test_rejects_duplicate_out_of_range_and_unpaired_operations(self):
        trace = next(full_trace(seed) for seed in range(1, 100)
                     if any(step["op"] == "wifi_on" for row in scenario.generate(seed, 3)["plan"][:2]
                            for step in row["burst"]))
        plan = replay.plan_for(trace)["plan"]
        round_number, restore = next((r, step["replay_index"]) for r, row in enumerate(plan)
                                     for step in row["burst"] if step["op"] == "wifi_on")
        for indices in ([restore, restore], [1000], [restore]):
            keep = list(trace["keep"])
            keep[round_number] = indices
            with self.assertRaises(ValueError):
                replay.plan_for(dict(trace, keep=keep))

    def test_deletes_chunks_and_preserves_a_reproducing_operation(self):
        trace = full_trace(7)
        evaluations = []
        saved = []

        def reproduces(candidate):
            evaluations.append(candidate)
            return 0 in candidate["keep"][0]

        replay.minimize(trace, reproduces, lambda candidate, minimal: saved.append((candidate, minimal)))
        self.assertGreater(len(evaluations), 1)
        self.assertEqual(saved[-1], (dict(trace, keep=[[0], []]), True))

    def test_incomplete_trial_keeps_previous_evidence(self):
        trace = full_trace(7)
        saved = Mock()
        replay.minimize(trace, lambda _: None, saved)
        saved.assert_called_with(trace, False)
        self.assertTrue(all(call.args == (trace, False) for call in saved.call_args_list))

    def test_inconclusive_deletion_yields_to_fresh_work_on_the_next_run(self):
        trace = full_trace(7)
        deferred = []
        first_run = Mock(side_effect=[None, replay.BudgetExhausted])
        replay.minimize(trace, first_run, Mock(), deferred=deferred)
        self.assertEqual(len(deferred), 1)
        first, next_candidate = [call.args[0] for call in first_run.call_args_list]
        self.assertNotEqual(first, next_candidate)
        prior = dict(trace=trace, signature="a", revision="one", deferred=deferred, minimal=False)
        carried = replay.carry_evidence(36, "a", trace, prior, "one")["deferred"]
        next_run = Mock(side_effect=replay.BudgetExhausted)
        replay.minimize(trace, next_run, Mock(), deferred=carried)
        next_run.assert_called_once_with(next_candidate)

    def test_revisits_inconclusive_deletions_before_marking_minimal(self):
        trace = full_trace(7)
        deferred = []
        seen = []

        def inconclusive_first(candidate):
            seen.append(candidate)
            return None if len(seen) == 1 else False

        saved = Mock()
        replay.minimize(trace, inconclusive_first, saved, deferred=deferred)
        saved.assert_called_with(trace, False)
        self.assertEqual(len(deferred), 1)
        seen.clear()
        replay.minimize(trace, lambda candidate: seen.append(candidate) or False, saved, deferred=deferred)
        saved.assert_called_with(trace, True)
        self.assertNotEqual(seen[0], seen[-1])
        self.assertEqual(deferred, [])

    def test_a_later_reduction_does_not_repeat_completed_trials_at_the_same_commit(self):
        trace = full_trace(7)
        saved = Mock()
        rejected = set()
        evaluate = Mock(side_effect=[False, replay.BudgetExhausted])
        replay.minimize(trace, evaluate, saved, rejected)
        first = evaluate.call_args_list[0].args[0]
        self.assertEqual(len(rejected), 1)
        evaluate.reset_mock(side_effect=True)
        evaluate.side_effect = lambda candidate: self.assertNotEqual(candidate, first)
        replay.minimize(trace, evaluate, saved, rejected)
        prior = dict(trace=trace, signature="a", revision="one", rejected=sorted(rejected), minimal=False)
        self.assertEqual(replay.carry_evidence(36, "a", trace, prior, "one")["rejected"], sorted(rejected))
        self.assertEqual(replay.carry_evidence(36, "a", trace, prior, "two")["rejected"], [])

    def test_a_trial_must_reach_a_workload_verdict_to_rule_out_a_deletion(self):
        target = "original failure"
        harness = {"result": "fail", "kind": "HARNESS", "round": 0, "signature": "failed install"}
        self.assertIsNone(replay.trial_result(harness, target))
        self.assertIsNone(replay.trial_result(dict(harness, round=1), target))
        self.assertTrue(replay.trial_result(dict(harness, signature=target), target))
        self.assertFalse(replay.trial_result(dict(harness, kind="INVARIANT", round=1), target))
        self.assertFalse(replay.trial_result({"result": "pass"}, target))

    def test_observed_failure_is_saved_before_device_diagnostics(self):
        def fail_in_round(runner):
            runner.api, runner.round = "36", 1
            raise run.Failure("INVARIANT", "copies", "a download was corrupted")

        with tempfile.TemporaryDirectory() as output:
            root = Path(output)

            def diagnostics(_):
                verdict = json.loads((root / "verdict.json").read_text())
                candidate = json.loads((root / "corpus-candidate.json").read_text())
                self.assertEqual(verdict["result"], "fail")
                self.assertEqual(candidate["signature"], verdict["signature"])

            with (patch.object(run.Run, "play", fail_in_round), patch.object(run, "save_diagnostics", diagnostics),
                  patch.object(sys, "argv", ["run.py", "--seed", "7", "--out", output,
                                             "--apk", "debug.apk", "--viewer", "viewer.apk", "--peer", "peer"]),
                  patch("builtins.print")):
                self.assertEqual(run.main(), 1)

    def test_interruption_preserves_attempted_prefix_and_does_not_replace_a_verdict(self):
        with tempfile.TemporaryDirectory() as output:
            root = Path(output)
            trace = replay.initial_trace(7, 3, 2, {(1, 0), (2, 0)})
            message = run.waits.timeout_description(600, 1, "the converging Sync job ends")
            signature = replay.signature("STUCK", None, "wait", message)
            replay.atomic_json(root / "progress.json", dict(trace=trace, phase="converge", replay="replay command",
                                                             wait=message, signature=signature))
            replay.recover_interrupted(root, 36, "revision", 19)
            evidence = json.loads((root / "corpus-candidate.json").read_text())
            verdict = json.loads((root / "verdict.json").read_text())
            self.assertEqual((evidence["trace"], evidence["signature"], evidence["run_number"]),
                             (trace, verdict["signature"], 19))
            self.assertEqual((verdict["round"], verdict["result"], verdict["api"], verdict["kind"]),
                             (2, "fail", 36, "INTERRUPTED"))
            self.assertIn("the converging Sync job ends", verdict["message"])
            confirmed = replay.carry_evidence(36, signature, full_trace(7), None, "revision", 18)
            replay.atomic_json(root / "confirmed.json", [confirmed])
            corpus = report.merge_corpus([root / "confirmed.json", root / "corpus-candidate.json"])
            self.assertEqual(corpus, [confirmed, evidence])
            replay.recover_interrupted(root, 34, "other", 20)
            self.assertEqual(json.loads((root / "verdict.json").read_text()), verdict)

    def test_a_budget_kill_is_one_failure_with_nothing_to_reduce(self):
        signatures = set()
        for phase, wait in (("converge", "the converging Sync job ends"), ("round", "Sync starts")):
            with self.subTest(phase=phase), tempfile.TemporaryDirectory() as output:
                root = Path(output)
                replay.atomic_json(root / "progress.json", dict(trace=full_trace(7), phase=phase, wait=wait,
                                                                 replay="replay command"))
                replay.atomic_json(root / "budget.json", dict(budget=1680, exit=124))
                replay.recover_interrupted(root, 36, "revision", 19)
                verdict = json.loads((root / "verdict.json").read_text())
                self.assertEqual((verdict["kind"], verdict["result"]), ("BUDGET", "fail"))
                self.assertIn(wait, verdict["message"])
                self.assertFalse((root / "corpus-candidate.json").exists())
                signatures.add(verdict["signature"])
        self.assertEqual(len(signatures), 1)

    def test_interrupted_replay_carries_only_matching_valid_reduction_state(self):
        with tempfile.TemporaryDirectory() as output:
            root = Path(output)
            trace = full_trace(7)
            progress = dict(trace=trace, phase="converge", wait="the converging Sync job ends", replay="replay command")
            replay.atomic_json(root / "progress.json", progress)
            replay.recover_interrupted(root, 36, "revision", 19)
            prior = json.loads((root / "corpus-candidate.json").read_text())
            prior.update(rejected=["1" * 24], deferred=["2" * 24])
            for reduction, expected in ((prior, (["1" * 24], ["2" * 24])),
                                        (dict(prior, revision="older"), ([], [])),
                                        (dict(prior, deferred=["bad"]), ([], []))):
                with self.subTest(reduction=reduction):
                    replay_dir = Path(tempfile.mkdtemp(dir=root))
                    replay.atomic_json(replay_dir / "progress.json", progress)
                    replay.atomic_json(replay_dir / "replay-plan.json", dict(trace, reduction=reduction))
                    replay.recover_interrupted(replay_dir, 36, "revision", 20)
                    updated = json.loads((replay_dir / "corpus-candidate.json").read_text())
                    self.assertEqual((updated["rejected"], updated["deferred"]), expected)

    def test_sparse_clip_offsets_point_to_physical_clusters(self):
        with tempfile.TemporaryDirectory() as tmp:
            clip = Path(tmp) / "clip.mkv"
            offsets = scale.matroska(clip, [b"jpeg"] * 4)
            self.assertLess(offsets[1], scale.GAP)
            self.assertGreater(offsets[2], scale.GAP)
            self.assertGreater(clip.stat().st_size, scale.GAP)
            self.assertLess(clip.stat().st_blocks * 512, 1024 * 1024)
            with clip.open("rb") as stream:
                for offset in offsets:
                    stream.seek(offset)
                    self.assertEqual(stream.read(4), bytes.fromhex("1f43b675"))
                # The cluster right after the gap starts at the 19 s cue and holds one second.
                cue = scale.element(0x1F43B675, scale.element(0xE7, scale.GAP_CUE) +
                                    scale.element(0xA3, bytes((0x81, 0, 0, 0x80)) + b"jpeg"))
                stream.seek(offsets[2] - len(cue))
                self.assertEqual(stream.read(len(cue)), cue)

    def test_vlc_position_follows_the_media_session_clock(self):
        session = ("  Sessions Stack - have 2 sessions:\n"
                   "    VLC org.videolan.vlc/VLC/8 (userId=0)\n      package=org.videolan.vlc\n"
                   "      state=PlaybackState {{state={state}, position=1000, buffered position=0, speed=1.0, "
                   "updated=636812, actions=4210523, custom actions=[], active item id=0, error=null}}\n"
                   "    MediaPlaybackService com.android.music/MediaPlaybackService/6 (userId=0)\n"
                   "      package=com.android.music\n      state=PlaybackState {{state=NONE(0), position=0, "
                   "buffered position=0, speed=0.0, updated=0, actions=516, custom actions=[], error=null}}\n")
        for state, dump, expected in (
            ("PLAYING(3)", "640.312 1200.00\n", 4500),
            ("PAUSED(2)", "640.312 1200.00\n", 1000),
            ("PLAYING(3)", "garbled\n", None),
        ):
            with self.subTest(state=state, dump=dump):
                android = Mock()
                android.dump.return_value = dump + session.format(state=state)
                self.assertEqual(scale.vlc_position(android), expected)


class ReportTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.jobs = json.loads((FIXTURES / "nightly-jobs.json").read_text())
        self.groups = report.collect_failures(self.root, self.jobs)
        self.signature = next(iter(self.groups))
        self.marker = f"<!-- resilience-signature:{self.signature} -->"

    def test_nightly_report_requires_a_restored_corpus_or_a_confirmed_empty_cache(self):
        cases = (
            ("present", "success", "", False, False),
            ("present", "success", "rc-v3-previous-1", False, False),
            ("present", "success", "rc-v3-previous-1", True, True),
            ("present", "failure", "rc-v3-previous-1", True, False),
            ("", "skipped", "", False, False),
            ("empty", "failure", "", False, False),
            ("empty", "skipped", "", False, True),
        )
        prior = replay.carry_evidence(34, self.signature, full_trace(7), None, "revision", 16)
        # The case of a closed issue ends; this run's own failures stay.
        closed = replay.carry_evidence(36, "3" * 24, full_trace(7), None, "revision", 16)
        issues = [[{"body": f"<!-- resilience-signature:{'3' * 24} -->", "state": "closed", "user": {"login": report.BOT}},
                   {"body": self.marker, "state": "open", "user": {"login": report.BOT}}]]
        for lookup, restore, matched, file_present, ready in cases:
            with self.subTest(lookup=lookup, restore=restore, matched=matched, file_present=file_present):
                root = Path(tempfile.mkdtemp(dir=self.root))
                corpus, output = root / "corpus.json", root / "output"
                if file_present:
                    replay.atomic_json(corpus, [prior, closed])
                args = ["report.py", "--artifacts", str(root), "--corpus", str(corpus), "--default-branch", "master"]
                env = dict(GITHUB_EVENT_NAME="schedule", GITHUB_REF="refs/heads/master", GITHUB_REPOSITORY=REPO,
                           GITHUB_RUN_ID="42", GITHUB_OUTPUT=str(output),
                           CORPUS_LOOKUP=lookup, CORPUS_RESTORE=restore, CORPUS_MATCHED_KEY=matched)
                with (patch.dict("os.environ", env), patch.object(sys, "argv", args),
                      patch.object(report, "gh", side_effect=[[{"jobs": self.jobs}], issues]),
                      patch.object(report, "publish", return_value=[]) as publish, patch("builtins.print")):
                    report.main()
                publish.assert_called_once()
                self.assertEqual(output.exists(), ready)
                self.assertEqual(corpus.exists(), file_present or ready)
                if ready:
                    self.assertEqual(output.read_text(), "corpus-ready=true\n")
                    self.assertEqual(json.loads(corpus.read_text()), [prior] if file_present else [])

    def test_signature_is_stable_across_timings_and_seed_specific_paths(self):
        signature = replay.signature
        message = "timed out after 12 s waiting for: 'Clip 001.mkv' is published; last observation: unknown"
        other = "timed out after 15 s waiting for: 'Clip 022.mkv' is published; last observation: false"
        self.assertEqual(signature("STUCK", None, "wait", message), signature("STUCK", None, "wait", other))
        self.assertNotEqual(signature("STUCK", None, "wait", message),
                            signature("STUCK", None, "wait", other.replace("published", "staged")))
        self.assertNotEqual(signature("STUCK", None, "wait", "waiting for 'Download now'"),
                            signature("STUCK", None, "wait", "waiting for 'Dismiss'"))

    def test_dry_run_groups_both_failed_jobs_without_touching_the_api(self):
        api = Mock()
        preview = report.publish(REPO, "42", self.groups, {}, dry_run=True, request=api)
        api.assert_not_called()
        self.assertEqual(len(preview), 1)
        self.assertEqual(preview[0]["occurrences"], 2)
        self.assertIn(self.marker, preview[0]["body"])

    def test_structured_evidence_overrides_workflow_category(self):
        artifact = self.root / "34-71-rounds.verdict.json"
        signature = "2" * 24
        replay.atomic_json(artifact, {"signature": signature, "kind": "INVARIANT", "invariant": "copies"})
        groups = report.collect_failures(self.root, self.jobs)
        self.assertEqual(groups[signature][0][1:], ("INVARIANT", "copies", None))
        self.assertEqual(len(groups[self.signature]), 1)

    def test_an_exploratory_job_reports_each_finding_with_its_replay(self):
        findings = [{"signature": digit * 24, "kind": "FUZZ", "invariant": name, "replay": f"replay {name}"}
                    for digit, name in (("4", "FuzzA"), ("5", "FuzzB"))]
        replay.atomic_json(self.root / "fuzz.verdict.json", {"result": "fail", "findings": findings})
        job = {"name": "Exploratory (fuzz)", "conclusion": "failure", "html_url": "log", "steps": []}
        walk = dict(job, name="Exploratory (walk) / Device scenario")
        groups = report.collect_failures(self.root, [job, walk])
        self.assertEqual(len(groups), 3)
        self.assertLess({"4" * 24, "5" * 24}, set(groups))
        preview = report.publish(REPO, "42", groups, {}, dry_run=True, workflow="Exploratory")
        self.assertIn("Nightly Exploratory failure", preview[0]["body"])
        self.assertIn("Replay: `replay FuzzA`", preview[0]["body"])

    def test_create_comment_on_closed_issue_and_skip_same_run(self):
        issue = {"number": 17, "body": self.marker, "state": "closed", "user": {"login": report.BOT}}
        issue_page = [[issue]]
        commands = [
            ("GET", f"{ISSUES}?state=all&creator=github-actions%5Bbot%5D&per_page=100"),
            ("GET", f"{ISSUES}/17/comments?per_page=100"),
        ]
        for run_id, answers, calls, expected in (
                ("41", [[], {"html_url": "issue"}], [commands[0], ("POST", ISSUES)], "opened"),
                ("42", [issue_page, [], {"html_url": "comment"}], [*commands, ("POST", f"{ISSUES}/17/comments")], "commented"),
                ("42", [issue_page, [[{"body": "<!-- resilience-run:42 -->", "user": {"login": report.BOT}}]]], commands, None)):
            api = Mock(side_effect=answers)
            found = report.known_issues(REPO, api)
            changes = report.publish(REPO, run_id, self.groups, found, dry_run=False, request=api)
            self.assertEqual([call.args[:2] for call in api.call_args_list], calls)
            self.assertEqual(changes[0]["action"] if changes else None, expected)

    def test_branch_arguments_cannot_enable_issue_writes(self):
        with (patch.dict("os.environ", {"GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_REF": "refs/heads/master"}),
              patch.object(sys, "argv", ["report.py", "--artifacts", ".", "--corpus", "corpus", "--default-branch", "master"]),
              patch.object(report, "gh") as api, patch("sys.stderr"),
              self.assertRaises(SystemExit) as result):
            report.main()
        self.assertEqual(result.exception.code, 2)
        api.assert_not_called()

    def test_corpus_favors_a_confirmed_smaller_trace(self):
        complete = full_trace(7)
        short = dict(complete, keep=[[], []])
        entry = {"api": 36, "signature": self.signature}
        current, candidate = [self.root / name for name in ("corpus.json", "corpus-candidate.json")]
        replay.atomic_json(current, [dict(entry, trace=short, minimal=True)])
        replay.atomic_json(candidate, dict(entry, trace=complete, minimal=False))
        self.assertEqual(report.merge_corpus([current, candidate]), [dict(entry, trace=short, minimal=True)])

    def test_corpus_prefers_a_confirmed_trace_from_the_current_commit(self):
        trace = full_trace(7)
        old = {"api": 36, "signature": self.signature, "trace": dict(trace, keep=[[], []]),
               "revision": "old", "run_number": 10, "minimal": True}
        current = dict(old, revision="current", trace=trace, run_number=11, minimal=False)
        previous_file, candidate_file = [self.root / name for name in ("corpus.json", "candidate.json")]
        replay.atomic_json(previous_file, [old])
        replay.atomic_json(candidate_file, current)
        self.assertEqual(report.merge_corpus([previous_file, candidate_file]), [current])

        replay.atomic_json(previous_file, [current])
        replay.atomic_json(candidate_file, old)
        self.assertEqual(report.merge_corpus([previous_file, candidate_file]), [current])

        shorter_on_same_commit = dict(old, revision="current")
        replay.atomic_json(candidate_file, shorter_on_same_commit)
        expected = dict(shorter_on_same_commit, run_number=current["run_number"])
        self.assertEqual(report.merge_corpus([previous_file, candidate_file]), [expected])
        replay.atomic_json(previous_file, [shorter_on_same_commit])
        replay.atomic_json(candidate_file, current)
        self.assertEqual(report.merge_corpus([previous_file, candidate_file]), [expected])
