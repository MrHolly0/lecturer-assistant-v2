import tempfile
import unittest
import zipfile
from pathlib import Path
from slide_notes import imported_notes


class SlideNotesTest(unittest.TestCase):
    def test_powerpoint_order_notes_threads_and_hidden_slides(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "lecture.pptx"
            with zipfile.ZipFile(path, "w") as z:
                z.writestr("ppt/presentation.xml", '<p xmlns:r="urn:r"><sldIdLst><sldId r:id="b"/><sldId r:id="a"/></sldIdLst></p>')
                z.writestr("ppt/_rels/presentation.xml.rels", '<rels><r Id="a" Type="/slide" Target="slides/s1.xml"/><r Id="b" Type="/slide" Target="slides/s9.xml"/></rels>')
                z.writestr("ppt/slides/s1.xml", '<sld show="0"/>')
                z.writestr("ppt/slides/s9.xml", '<sld/>')
                z.writestr("ppt/slides/_rels/s9.xml.rels", '<rels><r Id="n" Type="/notesSlide" Target="../notes/n.xml"/><r Id="c" Type="/comments" Target="../comments/c.xml"/><r Id="m" Type="/comments" Target="../comments/m.xml"/></rels>')
                z.writestr("ppt/notes/n.xml", '<spTree xmlns="urn:p"><sp><nvSpPr><nvPr><ph type="sldNum"/></nvPr></nvSpPr><p><t>9</t></p></sp><sp><nvSpPr><nvPr><ph type="body"/></nvPr></nvSpPr><p><t>Доклад</t><br/><t>чик</t></p></sp></spTree>')
                z.writestr("ppt/comments/c.xml", '<cmLst><cm><text>Классический</text></cm></cmLst>')
                z.writestr("ppt/comments/m.xml", '<cmLst xmlns="urn:m"><cm><replyLst><reply><txBody><p><t>Ответ</t></p></txBody></reply></replyLst><txBody><p><t>Современный</t></p></txBody></cm></cmLst>')
            expected = "Доклад\nчик\n\nКлассический\n\nСовременный\n\nОтвет"
            self.assertEqual(([expected, ""], None), imported_notes(path, 2, 2))
            self.assertEqual(([expected], None), imported_notes(path, 1, 1))

    def test_odp_note_excludes_slide_text_and_preserves_paragraphs(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "lecture.odp"
            with zipfile.ZipFile(path, "w") as z:
                z.writestr("content.xml", '<doc xmlns="urn:test"><presentation><page><frame><text-box><p>Visible</p></text-box></frame><notes><frame><text-box><p>А&amp;Б</p><p>До<span>клад</span><tab/>1</p></text-box></frame></notes></page></presentation></doc>')
            self.assertEqual((["А&Б\nДоклад\t1"], None), imported_notes(path, 1, 1))
