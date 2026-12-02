import { getDeck } from "./api/content-api";
import { lectureOdp, type ExportSlide } from "../shared/lib/lectureOdp";
import { drawStrokes, type LiveAnnotations } from "../shared/lib/drawStrokes";

async function loadImage(blob: Blob) {
  const image = new Image();
  const url = URL.createObjectURL(blob);
  try {
    image.src = url;
    await image.decode();
    return { width: image.naturalWidth, height: image.naturalHeight };
  } finally {
    URL.revokeObjectURL(url);
  }
}

export async function downloadLecture(
  courseId: string,
  deckId: string,
  title: string,
  annotations: LiveAnnotations,
  progress: (current: number, total: number) => void
) {
  const deck = await getDeck(courseId, deckId);
  if (!deck.slides.length) throw new Error("В презентации пока нет слайдов.");
  const slides: ExportSlide[] = [];
  let byteCount = 0;
  const limit = 100 * 1024 * 1024;
  for (const slide of deck.slides) {
    progress(slides.length + 1, deck.slides.length);
    const response = await fetch(slide.imageUrl);
    if (!response.ok) throw new Error(`Не удалось получить слайд ${slide.idx}. Повторите экспорт.`);
    const blob = await response.blob();
    const { width, height } = await loadImage(blob);
    const actions = annotations[String(slide.idx)];
    let ink: Uint8Array | undefined;
    if (actions?.length) {
      const canvas = document.createElement("canvas");
      canvas.width = width;
      canvas.height = height;
      drawStrokes(canvas, actions, width, height);
      const overlay = await new Promise<Blob>((resolve, reject) =>
        canvas.toBlob(
          (b) => (b ? resolve(b) : reject(new Error("Не удалось сохранить рисунок."))),
          "image/png"
        )
      );
      ink = new Uint8Array(await overlay.arrayBuffer());
    }
    byteCount += blob.size + (ink?.length ?? 0);
    if (byteCount > limit) throw new Error("Файл превышает предел обратной загрузки (100 МБ).");
    slides.push({
      image: new Uint8Array(await blob.arrayBuffer()),
      ink,
      width,
      height,
      text: slide.textExtract ?? "",
      note: slide.note?.content ?? ""
    });
  }
  const bytes = lectureOdp(slides);
  if (bytes.length > limit) throw new Error("Файл превышает предел обратной загрузки (100 МБ).");
  const url = URL.createObjectURL(
    new Blob([new Uint8Array(bytes)], { type: "application/vnd.oasis.opendocument.presentation" })
  );
  const link = document.createElement("a");
  link.href = url;
  link.download = (title.replace(/[\\/:*?"<>|]/g, "_").trim() || "Лекция") + ".odp";
  document.body.append(link);
  link.click();
  link.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 60000);
}
