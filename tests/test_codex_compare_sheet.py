"""Two reads that follow one answer sheet and write the same answer in two forms agree (2026-12-03).

A made-up booklet with a separate answer sheet, read on the phone's staged copy with the request that follows the
sheet: both reads gave the same answers and two of six items were marked as differing. One read wrote a lone box under
the question's own number ("3：…") and the other wrote the box's content alone; one put the working under 式： and the
other under the sheet's own heading for that box. An answer the reads do not settle is not shown on the glasses, so a
difference of form alone took two right answers off the display. Every example here is made up.
"""
import pytest

from tests.test_codex_compare_names import _item, _notes


def _booklet(third, fourth):
    """Six questions both reads name alike; the third and the fourth are written as given."""
    return [_item("1", "(1)", "84"), _item("1", "(2)", "11/12"), _item("2", "(1)", "54"), _item("2", "(2)", "30"),
            _item("", "3", third), _item("", "4", fourth)]


@pytest.mark.parametrize("one, other", [
    ("イ、エ", "3：イ、エ"),       # the lone box under the question's own number
    ("3：イ、エ", "イ、エ"),
    ("イ、エ", "3:イ エ"),
    ("イ、エ", "(3)：イ、エ"),
])
def test_a_lone_box_under_the_questions_own_number_is_its_content(one, other):
    assert _notes(_booklet(one, "6"), _booklet(other, "6")) == [""] * 6


def test_another_number_before_a_colon_is_not_taken_off():
    """A ratio, or a box that is not this question's: what stands before the colon is part of the answer."""
    notes = _notes(_booklet("2:5", "6"), _booklet("5", "6"))
    assert notes[4].startswith("2回の読みで不一致") and notes[:4] + notes[5:] == [""] * 5


@pytest.mark.parametrize("one, other", [
    ("答：6\n式：2x＝17−5＝12\nx＝6", "答：6\n途中の式：2x＝17−5＝12\nx＝12÷2＝6"),  # the sheet's own heading
    ("6\n式：2x＝12", "6\n途中式：2x＝12、x＝6"),
    ("6\n式：2x＝12", "6\n計算：2x＝12"),
    ("答：6\n式：2x＝12", "6\n式：2x＝12、x＝6"),                                 # the result under the box's word for it
    ("答え：6", "6"),
    ("解答：6\n式：2x＝12", "答：6\n考え方：両辺から5を引く"),
])
def test_the_working_under_the_sheets_heading_and_a_result_named_as_the_answer_are_the_same_answer(one, other):
    assert _notes(_booklet("イ、エ", one), _booklet("イ、エ", other)) == [""] * 6


def test_results_that_differ_are_still_marked():
    notes = _notes(_booklet("イ、エ", "答：6\n式：2x＝12"), _booklet("イ、エ", "答：7\n途中の式：2x＝14"))
    assert notes[5].startswith("2回の読みで不一致")
