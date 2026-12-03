import importlib.util
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "script" / "check_perf_hotspots.py"
spec = importlib.util.spec_from_file_location("check_perf_hotspots", SCRIPT)
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)


class PerformanceScannerTest(unittest.TestCase):
    def test_static_collection_is_exempt_and_later_function_is_checked(self):
        source = '''
private val rules: List<Pair<String, Regex>> = listOf(
    "a" to Regex("^(a|b)$"),
    "b" to Regex("https://example.com/(.*)"),
)
fun matcher(value: String) = Regex("dynamic").matches(value)
'''
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "Sample.kt"
            path.write_text(source, encoding="utf-8")
            self.assertEqual({"inline_regex": 1}, checker.scan_file(path))

    def test_collection_inside_function_is_not_exempt(self):
        source = '''
fun build() = listOf(
    Regex("first"),
    Regex("second"),
)
'''
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "Sample.kt"
            path.write_text(source, encoding="utf-8")
            self.assertEqual({"inline_regex": 2}, checker.scan_file(path))

    def test_multiline_literal_does_not_hide_later_hotspot(self):
        source = '''
private val rules = listOf(
    """ text ( """,
)
fun match() = Regex("dynamic")
'''
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "Sample.kt"
            path.write_text(source, encoding="utf-8")
            self.assertEqual({"inline_regex": 1}, checker.scan_file(path))

    def test_multiline_static_regex_declaration_is_not_inline(self):
        source = '''
object Rules {
    private val automationKeywords =
        Regex(
            "(browse|tap|swipe)",
            RegexOption.IGNORE_CASE,
        )
    fun matches(value: String) = automationKeywords.containsMatchIn(value)
}
fun dynamic(value: String) = value.replace(Regex("\\\\s+"), " ")
'''
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "Sample.kt"
            path.write_text(source, encoding="utf-8")
            self.assertEqual({"inline_regex": 1}, checker.scan_file(path))

    def test_member_declarations_do_not_hide_later_or_local_allocations(self):
        source = '''
object Rules {
    private val precompiled = Regex("constant")
    fun parse(value: String) {
        val aliases = listOf(
            Regex("first"),
            Regex("second"),
        )
        value.replace(Regex("third"), " ")
    }
}
'''
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "Sample.kt"
            path.write_text(source, encoding="utf-8")
            self.assertEqual({"inline_regex": 3}, checker.scan_file(path))

    def test_static_regex_list_declaration_is_not_inline(self):
        source = '''
object Rules {
    private val patterns = listOf(
        Regex("first"),
        Regex("second"),
    )
}
fun dynamic(value: String) = Regex("third").matches(value)
'''
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "Sample.kt"
            path.write_text(source, encoding="utf-8")
            self.assertEqual({"inline_regex": 1}, checker.scan_file(path))


if __name__ == "__main__":
    unittest.main()
