"""NLU 纯规则回归测试；只加载规则 AST，不启动服务或访问网络。"""
import ast
import datetime
import re
import unittest
from pathlib import Path


def load_rules():
    source = Path(__file__).with_name("app.py").read_text(encoding="utf-8")
    tree = ast.parse(source)
    wanted = {"META_QUESTION_RE", "RULES", "ACTION_FEEDBACK"}
    nodes = []
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(
                isinstance(target, ast.Name) and target.id in wanted for target in node.targets):
            nodes.append(node)
        elif isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and node.name in {
                "_is_meta_question", "_cn2int", "_match_rule"}:
            nodes.append(node)
    namespace = {"re": re, "datetime": datetime}
    exec(compile(ast.Module(body=nodes, type_ignores=[]), "app.py", "exec"), namespace)
    return namespace


class NluRuleTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.rules = load_rules()

    def test_general_questions_do_not_trigger_actions(self):
        questions = [
            "大模型是什么", "我想知道大模型是什么", "暂停播放是什么意思",
            "如何进入休眠模式", "电脑休眠是什么", "播放功能怎么用",
            "蓝牙是什么", "大模型能做什么",
        ]
        for text in questions:
            with self.subTest(text=text):
                self.assertIsNone(self.rules["_match_rule"](text))

    def test_explicit_controls_still_work(self):
        pause = self.rules["_match_rule"]("暂停")
        self.assertEqual("pause", pause["action"])
        volume = self.rules["_match_rule"]("音量调大一点")
        self.assertEqual("vol_up", volume["action"])

    def test_music_requests_still_work(self):
        result = self.rules["_match_rule"]("播放周杰伦的晴天")
        self.assertEqual("music", result["type"])
        self.assertEqual("周杰伦的晴天", result["query"])


if __name__ == "__main__":
    unittest.main()
