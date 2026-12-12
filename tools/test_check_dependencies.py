import unittest
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_dependencies


class DependencyParseTest(unittest.TestCase):
    def test_parses_resolved_tree_and_ignores_constraints(self):
        text = """
+--- androidx.core:core-ktx:1.17.0
|    +--- androidx.annotation:annotation:1.9.1
|    \\--- org.jetbrains.kotlin:kotlin-stdlib:2.2.0
+--- com.squareup.okhttp3:okhttp:5.3.2 (*)
\\--- project :app
     +--- com.example:shown:1.0.0 -> 1.0.1
"""
        parsed = check_dependencies.parse(text)
        names = {(d.name, d.version) for d in parsed}
        self.assertIn(("androidx.core:core-ktx", "1.17.0"), names)
        self.assertIn(("com.squareup.okhttp3:okhttp", "5.3.2"), names)
        self.assertNotIn(("com.example:shown", "1.0.0"), names)

    def test_maps_osv_results_by_position(self):
        deps = [check_dependencies.Dependency("a", "b", "1.0")]
        response = {"results": [{"vulns": [{"id": "OSV-1"}]}]}
        self.assertEqual([["OSV-1"]], [ids for _, ids in check_dependencies.findings(deps, response)])


if __name__ == "__main__":
    unittest.main()
