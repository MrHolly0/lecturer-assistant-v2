import { strToU8, zipSync, type Zippable } from "fflate";

export interface ExportSlide {
  image: Uint8Array;
  ink?: Uint8Array;
  width: number;
  height: number;
  text: string;
  note: string;
}

const mime = "application/vnd.oasis.opendocument.presentation";
const namespaces = `xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
 xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0"
 xmlns:presentation="urn:oasis:names:tc:opendocument:xmlns:presentation:1.0"
 xmlns:style="urn:oasis:names:tc:opendocument:xmlns:style:1.0"
 xmlns:svg="urn:oasis:names:tc:opendocument:xmlns:svg-compatible:1.0"
 xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"
 xmlns:fo="urn:oasis:names:tc:opendocument:xmlns:xsl-fo-compatible:1.0"
 xmlns:xlink="http://www.w3.org/1999/xlink" office:version="1.3"`;

function xml(value: string) {
  // Only XML 1.0 characters can occur in the serialized document.
  return Array.from(value)
    .filter((c) => {
      const n = c.codePointAt(0)!;
      return (
        n === 9 ||
        n === 10 ||
        n === 13 ||
        (n >= 32 && n <= 0xd7ff) ||
        (n >= 0xe000 && n <= 0xfffd) ||
        n >= 0x10000
      );
    })
    .join("")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
}
function paragraphs(value: string) {
  return value
    .split(/\r\n?|\n/)
    .map(
      (line) =>
        "<text:p>" +
        xml(line)
          .replace(/ +/g, (spaces) =>
            spaces.length === 1 ? " " : `<text:s text:c="${spaces.length}"/>`
          )
          .replace(/\t/g, "<text:tab/>") +
        "</text:p>"
    )
    .join("");
}

export function lectureOdp(slides: ExportSlide[]) {
  const archive: Zippable = { mimetype: [strToU8(mime), { level: 0 }] };
  const entries: string[] = [];
  function add(path: string, content: Uint8Array, type: string) {
    archive[path] = [content, { level: type === "image/png" ? 0 : 6 }];
    entries.push(
      `<manifest:file-entry manifest:full-path="${path}" manifest:media-type="${type}"/>`
    );
  }
  const layouts: string[] = [],
    masters: string[] = [];
  const pages = slides.map((slide, idx) => {
    const n = idx + 1;
    const width = 28,
      height = (width * slide.height) / slide.width;
    layouts.push(
      `<style:page-layout style:name="L${n}"><style:page-layout-properties fo:page-width="${width}cm" fo:page-height="${height}cm" fo:margin="0cm"/></style:page-layout>`
    );
    masters.push(`<style:master-page style:name="M${n}" style:page-layout-name="L${n}"/>`);
    const frame = `svg:x="0cm" svg:y="0cm" svg:width="${width}cm" svg:height="${height}cm"`;
    function picture(layer: string, bytes: Uint8Array) {
      const path = `Pictures/${n}-${layer}.png`;
      add(path, bytes, "image/png");
      return `<draw:frame draw:name="${layer}" ${frame}><draw:image xlink:href="${path}" xlink:type="simple" xlink:show="embed" xlink:actuate="onLoad"/></draw:frame>`;
    }
    return `<draw:page draw:name="Slide ${n}" draw:master-page-name="M${n}">
<draw:frame draw:name="SlideText" ${frame}><draw:text-box>${paragraphs(slide.text)}</draw:text-box></draw:frame>
${picture("Original", slide.image)}
${slide.ink ? picture("Ink", slide.ink) : ""}
<presentation:notes><draw:frame presentation:class="notes" svg:x="1cm" svg:y="4cm" svg:width="18cm" svg:height="15cm"><draw:text-box>${paragraphs(slide.note)}</draw:text-box></draw:frame></presentation:notes>
</draw:page>`;
  });
  add(
    "styles.xml",
    strToU8(
      `<office:document-styles ${namespaces}><office:styles/><office:automatic-styles>${layouts.join("")}</office:automatic-styles><office:master-styles>${masters.join("")}</office:master-styles></office:document-styles>`
    ),
    "text/xml"
  );
  add(
    "content.xml",
    strToU8(
      `<office:document-content ${namespaces}><office:body><office:presentation>${pages.join("\n")}</office:presentation></office:body></office:document-content>`
    ),
    "text/xml"
  );
  add(
    "Editing.txt",
    strToU8(
      [
        "Ассистент лектора. Формат обмена v1, OpenDocument Presentation 1.3.",
        "Порядок draw:page в content.xml задаёт порядок слайдов.",
        "В presentation:notes находятся заметки преподавателя. Редактируйте абзацы text:p.",
        "Для замены видимого текста измените текстовую рамку SlideText и удалите рамку Original только с этого слайда.",
        "Original хранит исходный вид слайда, Ink — прозрачный рисунок занятия поверх него.",
        "Сохраните остальные слайды и каталог Pictures. Верните файл ODP, поместив mimetype первым в ZIP без сжатия."
      ].join("\n")
    ),
    "text/plain"
  );
  archive["META-INF/manifest.xml"] = strToU8(
    `<manifest:manifest xmlns:manifest="urn:oasis:names:tc:opendocument:xmlns:manifest:1.0" manifest:version="1.3"><manifest:file-entry manifest:full-path="/" manifest:media-type="${mime}" manifest:version="1.3"/>${entries.join("")}</manifest:manifest>`
  );
  return zipSync(archive);
}
