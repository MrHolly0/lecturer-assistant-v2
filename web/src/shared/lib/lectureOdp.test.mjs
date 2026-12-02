import test from "node:test";
import assert from "node:assert/strict";
import { unzipSync, strFromU8 } from "fflate";
import { lectureOdp } from "./lectureOdp.ts";

test("ODP preserves slide order, private notes and a separate ink layer", () => {
  const original = Uint8Array.of(1, 2), ink = Uint8Array.of(3, 4);
  const slide = { image: original, width: 1600, height: 900, text: "A < B", note: "one\ntwo & three" };
  const bytes = lectureOdp([slide, { ...slide, ink, note: "second" }]);
  const files = unzipSync(bytes);
  assert.equal(Object.keys(files)[0], "mimetype");
  assert.equal(bytes[8], 0);
  assert.equal(strFromU8(files.mimetype), "application/vnd.oasis.opendocument.presentation");
  const content = strFromU8(files["content.xml"]);
  assert.match(content, /draw:name="Slide 1"[\s\S]*draw:name="Slide 2"/);
  assert.match(content, /<text:p>A &lt; B<\/text:p>/);
  assert.match(content, /<presentation:notes>[\s\S]*<text:p>one<\/text:p><text:p>two &amp; three<\/text:p>/);
  assert.deepEqual(files["Pictures/2-Ink.png"], ink);
  assert.deepEqual(files["Pictures/1-Original.png"], original);
  assert.equal(files["Pictures/1-Ink.png"], undefined);
  assert.match(strFromU8(files["META-INF/manifest.xml"]), /Pictures\/2-Ink.png/);
});
