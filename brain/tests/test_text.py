"""Run with:  python -m unittest discover -s tests   (from the brain folder)"""
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from narrato_brain.audio import id3_tag  # noqa: E402
from narrato_brain.extract import clean_text, load_book, split_chapters  # noqa: E402
from narrato_brain.jobs import safe_name  # noqa: E402
from narrato_brain.tts import sentence_pieces  # noqa: E402


class Chapters(unittest.TestCase):
    def test_finds_chapter_headings(self):
        text = "Chapter 1\n\nIt began.\n\nChapter 2: The Gate\n\nIt ended."
        chs = split_chapters(text, "Book")
        self.assertEqual([c.title for c in chs], ["Chapter 1", "Chapter 2: The Gate"])
        self.assertEqual(chs[1].text, "It ended.")

    def test_no_headings_makes_parts(self):
        text = "\n\n".join(["word " * 100] * 120)
        chs = split_chapters(text, "Book", part_words=5000)
        self.assertGreater(len(chs), 1)
        self.assertTrue(all(c.title.startswith("Part") for c in chs))

    def test_short_text_keeps_book_title(self):
        self.assertEqual(split_chapters("Just a note.", "My Note")[0].title, "My Note")

    def test_dialogue_is_not_a_heading(self):
        text = "Chapter 1\n\nPart of me wanted to run, she said, and I agreed with her completely.\n\nChapter 2\n\nMore."
        self.assertEqual(len(split_chapters(text, "B")), 2)


class Text(unittest.TestCase):
    def test_joins_hyphenated_words(self):
        self.assertEqual(clean_text("won-\nderful"), "wonderful")

    def test_sentences_keep_abbreviations(self):
        pieces = [p for p, _ in sentence_pieces("Mr. Smith left. Dr. Jones stayed!", max_chars=20)]
        self.assertIn("Mr. Smith left.", pieces)
        self.assertTrue(any(p.startswith("Dr. Jones") for p in pieces))

    def test_long_sentence_is_cut(self):
        pieces = sentence_pieces("word, " * 200, max_chars=100)
        self.assertTrue(all(len(p) <= 101 for p, _ in pieces))

    def test_paragraph_end_marked(self):
        pieces = sentence_pieces("One. Two.\n\nThree.")
        self.assertEqual([e for _, e in pieces][-1], True)

    def test_safe_file_names(self):
        self.assertEqual(safe_name('Who? "Me": a/b'), "Who Me ab")
        self.assertEqual(safe_name("..."), "Untitled")

    def test_id3_header(self):
        tag = id3_tag("Chapter 1", "Book", "Author", 1, 10)
        self.assertTrue(tag.startswith(b"ID3\x03"))


class Files(unittest.TestCase):
    def test_txt_file(self):
        with tempfile.TemporaryDirectory() as td:
            p = Path(td, "source.txt")
            p.write_text("Chapter 1\n\nHello there.\n\nChapter 2\n\nBye now.", encoding="utf-8")
            book = load_book(p, "My_Great Book.txt")
            self.assertEqual(book.title, "My Great Book")
            self.assertEqual(len(book.chapters), 2)

    def test_rejects_unknown_type(self):
        with tempfile.TemporaryDirectory() as td:
            p = Path(td, "x.exe")
            p.write_bytes(b"MZ")
            with self.assertRaises(ValueError):
                load_book(p)


if __name__ == "__main__":
    unittest.main()


class Expression(unittest.TestCase):
    def test_delivery(self):
        from narrato_brain.expression import plan

        lines = plan('"Run!" she shouted.\n\nShe whispered goodbye...\n\n* * *\n\nMorning came. It was calm.')
        by_text = {ln.text: ln for ln in lines}
        self.assertGreater(by_text['"Run!" she shouted.'].speed, 1.0)
        self.assertLess(by_text["She whispered goodbye..."].speed, 1.0)
        self.assertGreaterEqual(by_text["She whispered goodbye..."].pause, 1.6)  # scene break after
        self.assertNotIn("* * *", by_text)

    def test_flat_mode(self):
        from narrato_brain.expression import plan

        self.assertTrue(all(ln.speed == 1.0 for ln in plan("Hi! Bye.", expressive=False)))
