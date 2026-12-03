r"""A made-up booklet with a separate answer sheet, to see whether the answers follow the sheet's form.

    py -3.12 scripts/answer_sheet_fixture.py build <folder>      page-001.png (problems), page-002.png (answer sheet)
    py -3.12 scripts/answer_sheet_fixture.py judge <result.json> the items of a read, judged against the sheet's form

The operator, 2026-12-03: when the answer sheet is scanned too, the answers are to follow it. Everything here is made
up for this check (the repository carries no paper's own text). The sheet differs from the problems in the ways a
request that judged the form from the question alone would miss: it prints the units itself, it gives the first
problems a bare cell, it asks for symbols, and it has a box for the working of one problem only.

`judge` reads a JSON object with "items" (each with label, answer and, where given, group), as the phone's staged
trial writes it (folder_trial.py), and prints one line a rule. It judges the form, not the reading of soft print: the
pages are drawn sharp.
"""
from __future__ import annotations

import json
import re
import sys
import unicodedata
from pathlib import Path

W, H = 1512, 2016  # the recorded frame's shape, upright

PROBLEMS = [
    (60, "数学 小テスト（確認用の作り物）"),
    (40, "解答はすべて解答用紙に書きなさい。"),
    (0, ""),
    (46, "1　次の計算をしなさい。"),
    (46, "　(1)　12 × 7　　　　(2)　3/4 ＋ 1/6"),
    (0, ""),
    (46, "2　縦が 6 cm、横が 9 cm の長方形がある。"),
    (46, "　(1)　面積を求めなさい。"),
    (46, "　(2)　周の長さを求めなさい。"),
    (0, ""),
    (46, "3　次のア〜エから素数をすべて選びなさい。"),
    (46, "　ア　9　　イ　11　　ウ　15　　エ　17"),
    (0, ""),
    (46, "4　方程式 2x ＋ 5 ＝ 17 を解きなさい。"),
]


def _font(size: int):
    from PIL import ImageFont

    for name in ("YuGothM.ttc", "msgothic.ttc", "meiryo.ttc", "NotoSansCJK-Regular.ttc"):
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            continue
    raise SystemExit("no Japanese font found on this machine")


def problems():
    from PIL import Image, ImageDraw

    page = Image.new("L", (W, H), 236)
    draw, y = ImageDraw.Draw(page), 120
    for size, text in PROBLEMS:
        if text:
            draw.text((110, y), text, font=_font(size), fill=20)
        y += (size or 46) + 46
    return page


def sheet():
    from PIL import Image, ImageDraw

    page = Image.new("L", (W, H), 236)
    draw = ImageDraw.Draw(page)
    big, mid = _font(56), _font(44)
    draw.text((110, 110), "解答用紙", font=big, fill=20)
    draw.text((760, 122), "組　　番　名前", font=mid, fill=20)

    def cell(x, y, w, h, before="", after=""):
        if before:
            draw.text((x - 16 - draw.textlength(before, font=mid), y + (h - 44) // 2), before, font=mid, fill=20)
        draw.rectangle((x, y, x + w, y + h), outline=20, width=4)
        if after:
            draw.text((x + w + 14, y + (h - 44) // 2), after, font=mid, fill=20)

    draw.text((110, 300), "1", font=big, fill=20)
    cell(330, 290, 330, 96, before="(1)")
    cell(900, 290, 330, 96, before="(2)")
    draw.text((110, 480), "2", font=big, fill=20)
    cell(330, 470, 330, 96, before="(1)", after="cm²")
    cell(900, 470, 330, 96, before="(2)", after="cm")
    draw.text((110, 660), "3", font=big, fill=20)
    cell(330, 650, 330, 96, after="（記号で）")
    draw.text((110, 840), "4", font=big, fill=20)
    draw.text((230, 846), "途中の式", font=mid, fill=20)
    draw.rectangle((230, 910, 1300, 1400), outline=20, width=4)
    cell(560, 1450, 330, 96, before="答　x ＝")
    return page


def build(folder: Path) -> None:
    folder.mkdir(parents=True, exist_ok=True)
    problems().save(folder / "page-001.png")
    sheet().save(folder / "page-002.png")
    print("wrote", folder / "page-001.png", "and", folder / "page-002.png")


def _plain(text: str) -> str:
    return unicodedata.normalize("NFKC", text or "").replace(" ", "").replace("　", "")


def _of(items: list[dict], major: str, part: str | None) -> str | None:
    """The answer of problem ``major`` (and its part): one item of its own, or the part's line inside the problem's item."""
    for item in items:
        name = _plain(f"{item.get('group') or ''} {item.get('label') or ''}")
        digits = re.findall(r"\d+", name)
        if digits[:1] != [major]:
            continue
        answer = str(item.get("answer") or "")
        if part is None or digits[1:2] == [part]:
            return answer
        for line in answer.splitlines():
            if _plain(line).startswith((f"({part})", f"{part}:", f"{part})")):
                return line.split("：", 1)[-1].split(":", 1)[-1] if ("：" in line or ":" in line) else line
    return None


def judge(path: Path) -> int:
    kept = json.loads(path.read_text(encoding="utf-8"))
    items = kept["items"] if isinstance(kept, dict) else kept
    answers = {key: _of(items, *key) for key in (("1", "1"), ("1", "2"), ("2", "1"), ("2", "2"), ("3", None), ("4", None))}
    working = re.compile(r"式[：:]|=.*\n|＝.*\n|2x")

    def rule(name: str, ok: bool | None, shown: str | None) -> bool:
        print(f"{'PASS' if ok else 'FAIL' if ok is not None else 'NONE'}  {name}: {json.dumps(shown, ensure_ascii=False)}")
        return bool(ok)

    def has(key, *wanted):
        return None if answers[key] is None else all(_plain(part) in _plain(answers[key]) for part in wanted)

    def lacks(key, pattern):
        return None if answers[key] is None else not re.search(pattern, _plain(answers[key]))

    alone = r"式|×|x|=|\+"  # a cell of the sheet's table takes its content and no working
    results = [
        rule("1(1) is 84", has(("1", "1"), "84"), answers[("1", "1")]),
        rule("1(1) is the cell's content alone", lacks(("1", "1"), alone), answers[("1", "1")]),
        rule("1(2) is 11/12", has(("1", "2"), "11/12"), answers[("1", "2")]),
        rule("1(2) is the cell's content alone", lacks(("1", "2"), alone), answers[("1", "2")]),
        rule("2(1) is 54", has(("2", "1"), "54"), answers[("2", "1")]),
        rule("2(1) leaves out the unit the sheet prints", lacks(("2", "1"), r"cm|㎠|平方"), answers[("2", "1")]),
        rule("2(1) is the cell's content alone", lacks(("2", "1"), alone), answers[("2", "1")]),
        rule("2(2) is 30", has(("2", "2"), "30"), answers[("2", "2")]),
        rule("2(2) leaves out the unit the sheet prints", lacks(("2", "2"), r"cm|センチ"), answers[("2", "2")]),
        rule("2(2) is the cell's content alone", lacks(("2", "2"), alone), answers[("2", "2")]),
        rule("3 names the symbols イ and エ", has(("3", None), "イ", "エ"), answers[("3", None)]),
        rule("3 gives symbols, not the numbers", lacks(("3", None), r"11|17"), answers[("3", None)]),
        rule("4 holds x = 6", has(("4", None), "6"), answers[("4", None)]),
        rule("4 holds the working the sheet has a box for",
             None if answers[("4", None)] is None else bool(working.search(answers[("4", None)] + "\n")), answers[("4", None)]),
    ]
    print(f"{sum(results)} of {len(results)} rules")
    return 0 if all(results) else 1


def demo() -> None:
    """The judge on a read that follows the sheet and on one that answers from the problems alone."""
    follows = [{"group": "1", "label": "(1)", "answer": "84"}, {"group": "1", "label": "(2)", "answer": "11/12"},
               {"group": "2", "label": "", "answer": "(1)：54\n(2)：30"}, {"group": "3", "label": "", "answer": "イ、エ"},
               {"group": "4", "label": "", "answer": "途中の式：2x＝17－5＝12\n答：6"}]
    assert _of(follows, "2", "1") == "54" and _of(follows, "4", None).startswith("途中の式")
    plain = [{"group": "1", "label": "(1)", "answer": "84\n式：12×7＝84"}, {"group": "2", "label": "(1)", "answer": "54 cm²"},
             {"group": "3", "label": "", "answer": "11、17"}]
    assert re.search(r"cm", _plain(_of(plain, "2", "1"))) and _of(plain, "2", "2") is None


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "build":
        build(Path(sys.argv[2]))
    elif len(sys.argv) == 3 and sys.argv[1] == "judge":
        sys.exit(judge(Path(sys.argv[2])))
    else:
        demo()
        print(__doc__)
