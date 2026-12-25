"""Tests of what the end-to-end run reads from the device log."""

import unittest
from unittest.mock import create_autospec, patch

from dev.e2e.device import Device, Failure
from dev.e2e.run import Scenario, stops_without_job

RUN = "WorkGenerationalId(workSpecId=eddb9961-4573-4787-96e7-83644ce820d5, generation=0)"
MET = f"D WM-GreedyScheduler: Constraints met: Scheduling work ID {RUN}"
JOB = f"D WM-SystemJobService: onStartJob for {RUN}"
BLOCKED = "D WM-WorkConstraintsTrack: NetworkRequestConstraintController onBlockedStatusChanged callback true"
UNBLOCKED = "D WM-WorkConstraintsTrack: NetworkRequestConstraintController onBlockedStatusChanged callback false"
STOP = f"D WM-GreedyScheduler: Constraints not met: Cancelling work ID {RUN}"
STOP_JOB = f"D WM-SystemJobService: onStopJob for {RUN}"


class StopsWithoutJobTest(unittest.TestCase):
    def count(self, *lines):
        return stops_without_job("\n".join(lines))

    def test_a_blocked_process_stops_a_run_without_a_job(self):
        self.assertEqual(1, self.count(MET, BLOCKED, STOP))
        self.assertEqual(1, self.count(MET, BLOCKED, STOP, UNBLOCKED, JOB, MET))
        self.assertEqual(1, self.count(MET, JOB, STOP_JOB, MET, BLOCKED, STOP))
        self.assertEqual(2, self.count(MET, BLOCKED, STOP, UNBLOCKED, MET, BLOCKED, STOP))

    def test_other_stops_do_not_count(self):
        self.assertEqual(0, self.count(MET, STOP))
        self.assertEqual(0, self.count(MET, BLOCKED, UNBLOCKED, STOP))
        self.assertEqual(0, self.count(MET, JOB, BLOCKED, STOP, STOP_JOB))
        self.assertEqual(0, self.count(JOB, MET, BLOCKED, STOP_JOB, STOP))


class LogSoFarTest(unittest.TestCase):
    def setUp(self):
        self.scenario = Scenario.__new__(Scenario)
        self.scenario.device = create_autospec(Device, instance=True)

    def marker(self):
        return self.scenario.device.require.call_args.args[-1]

    def test_the_record_is_read_until_it_has_caught_up(self):
        texts = iter([lambda: "stop\n", lambda: f"stop\nstop\n{self.marker()}\n"])
        with patch.object(Scenario, "log_texts", lambda _: [next(texts)()]):
            self.assertTrue(self.scenario.log_so_far().startswith("stop\nstop\n"))

    def test_a_record_that_stays_behind_fails(self):
        with patch.object(Scenario, "log_texts", lambda _: ["stop\n"]), \
                patch("dev.e2e.run.monotonic", side_effect=[0, 1, 31]), self.assertRaises(Failure):
            self.scenario.log_so_far()


if __name__ == "__main__":
    unittest.main()
