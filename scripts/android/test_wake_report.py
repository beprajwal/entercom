"""Synthetic algorithm-test rows, never field evidence."""
import importlib.util
from pathlib import Path
import unittest

class WakeReportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        spec=importlib.util.spec_from_file_location("wake_report",Path(__file__).with_name("wake-report.py"))
        cls.module=importlib.util.module_from_spec(spec);spec.loader.exec_module(cls.module)
    def row(self,time,event,condition="REST",**values):
        return dict(time_ms=str(time),condition=condition,event=event,expected="",actual="",latency_ms="",said_to_chirp_ms="",battery_percent="",timing_quality="",**values)
    def test_missing_observations_never_pass(self):
        report=self.module.summarize([])
        self.assertEqual("NOT MEASURED",report["false_wakes_per_hour"]["status"])
        self.assertEqual("NOT MEASURED",report["miss_percent_REST"]["status"])
    def test_wake_miss_grammar_and_false_exposure_denominators(self):
        rows=[self.row(i,"missed" if i<2 else "wake") for i in range(20)]
        rows += [dict(self.row(30+i,"command"),expected="HAZARD",actual="HAZARD" if i<18 else "LEFT") for i in range(20)]
        rows += [self.row(100,"start","CONVERSATION"),self.row(200,"false","CONVERSATION"),self.row(7200100,"stop","CONVERSATION")]
        report=self.module.summarize(rows)
        self.assertEqual(10,report["miss_percent_REST"]["value"])
        self.assertEqual(90,report["key_accuracy_percent"]["value"])
        self.assertEqual(.5,report["false_wakes_per_hour"]["value"])
    def test_estimated_said_time_cannot_pass_latency(self):
        rows=[dict(self.row(0,"wake"),said_to_chirp_ms="100",timing_quality="Estimated")]
        self.assertEqual("NOT MEASURED",self.module.summarize(rows)["said_to_chirp_p95_ms"]["status"])
    def test_charging_or_counter_reset_invalidates_battery(self):
        rows=[dict(self.row(0,"battery"),battery_percent="90"),dict(self.row(3600000,"battery"),battery_percent="95")]
        self.assertEqual("INVALID",self.module.summarize(rows)["battery_percent_per_hour"]["status"])
    def test_csv_headers_and_monotonic_timestamps_are_validated(self):
        with self.assertRaises(ValueError):self.module.validate([dict(self.row(5,"wake")),dict(self.row(4,"wake"))])
        with self.assertRaises(ValueError):self.module.validate([{"event":"wake"}])
if __name__=="__main__":unittest.main()
