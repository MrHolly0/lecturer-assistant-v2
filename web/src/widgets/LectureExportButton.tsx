import { useState } from "react";
import { Download } from "lucide-react";
import { toast } from "sonner";
import { DropdownMenuItem } from "../shared/ui/dropdown-menu";
import { Button } from "../shared/ui/button";
import type { LiveAnnotations } from "../shared/lib/drawStrokes";

export function LectureExportButton({
  courseId,
  deckId,
  title,
  annotations,
  compact,
  menuItem
}: {
  courseId: string;
  deckId: string;
  title: string;
  annotations?: LiveAnnotations;
  compact?: boolean;
  menuItem?: boolean;
}) {
  const [progress, setProgress] = useState("");
  const label = annotations ? "Скачать лекцию с рисунками (ODP)" : "Скачать лекцию (ODP)";
  async function download() {
    setProgress("Подготовка…");
    try {
      const { downloadLecture } = await import("../app/lectureExport");
      await downloadLecture(courseId, deckId, title, annotations ?? {}, (current, total) =>
        setProgress(`Слайд ${current} из ${total}`)
      );
    } catch (error) {
      toast.error(error instanceof Error ? error.message : "Не удалось скачать лекцию.");
    } finally {
      setProgress("");
    }
  }
  if (menuItem)
    return (
      <DropdownMenuItem
        disabled={Boolean(progress)}
        onSelect={(event) => {
          event.preventDefault();
          void download();
        }}
      >
        <Download aria-hidden="true" /> {progress || label}
      </DropdownMenuItem>
    );
  return (
    <Button
      type="button"
      variant={compact ? "ghost" : "outline"}
      size={compact ? "icon" : "default"}
      disabled={Boolean(progress)}
      onClick={download}
      title={progress || label}
      aria-label={progress || label}
    >
      <Download size={17} aria-hidden="true" />
      {!compact && (progress || label)}
    </Button>
  );
}
