import {
  ChevronDown,
  CircleHelp,
  Monitor,
  Pause,
  PenLine,
  PanelRightClose,
  PanelRightOpen,
  Play,
  QrCode,
  Square,
  Wrench
} from "lucide-react";
import {
  setLiveProjectionCode,
  type LiveConnectionState,
  type LiveSession
} from "../app/api/live-api";
import { useState } from "react";
import { useSearchParams } from "react-router-dom";
import { useMutation } from "@tanstack/react-query";
import { toast } from "sonner";
import { getMaxWebApp } from "../app/max/bridge";
import { useMaxBridge } from "../app/max/context";
import { buildMaxJoinUrl } from "../app/max/deepLink";
import { LocalQrCode } from "./LocalQrCode";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle
} from "../shared/ui/dialog";
import {
  DropdownMenu,
  DropdownMenuCheckboxItem,
  DropdownMenuContent,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger
} from "../shared/ui/dropdown-menu";
import { ConfirmActionButton } from "./ConfirmActionButton";
import { Button } from "../shared/ui/button";
import { SessionGroups } from "./SessionGroups";
import { ScreenShareControls } from "./ScreenShareControls";
import { ProjectorSetup } from "./ProjectorSetup";
import { openProjectionWindow } from "../app/projection/browserProjection";
import { screenShare } from "../app/sharing/screenShare";

import { LectureExportButton } from "./LectureExportButton";
import type { LiveAnnotations } from "../shared/lib/drawStrokes";

interface PresenterTopbarProps {
  annotations: LiveAnnotations;
  courseId: string;
  session: LiveSession;
  panelOpen: boolean;
  onTogglePanel: () => void;
  drawing: boolean;
  pausePending: boolean;
  resumePending: boolean;
  endPending: boolean;
  connection: LiveConnectionState;
  syncedAt: Date | null;
  syncing: boolean;
  syncError: boolean;
  commandsBlocked: boolean;
  onRefresh: () => void;
  onDrawingChange: (active: boolean) => void;
  onSessionChange: (session: LiveSession) => void;
  onPause: () => void;
  onResume: () => void;
  onEnd: () => void;
}

export function PresenterTopbar({
  courseId,
  session,
  annotations,
  panelOpen,
  onTogglePanel,
  drawing,
  pausePending,
  resumePending,
  endPending,
  connection,
  syncedAt,
  syncing,
  syncError,
  commandsBlocked,
  onRefresh,
  onDrawingChange,
  onSessionChange,
  onPause,
  onResume,
  onEnd
}: PresenterTopbarProps) {
  const maxEnvironment = useMaxBridge();
  const [query, setQuery] = useSearchParams();
  const [connectionOpen, setConnectionOpen] = useState(false);
  const [projectorOpen, setProjectorOpen] = useState(query.get("projector") === "setup");
  const closeProjectionSetup = () => {
    setProjectorOpen(false);
    if (query.get("projector") === "setup") {
      const next = new URLSearchParams(query);
      next.delete("projector");
      setQuery(next, { replace: true });
    }
  };
  const connectionCurrent = connection === "connected" || connection === "polling";
  const sessionActive = session.status === "LIVE" || session.status === "PAUSED";
  const showJoinCode = session.showJoinCode;
  const joinUrl = buildMaxJoinUrl(session.joinCode);
  const openProjection = () => {
    if (maxEnvironment.isMax && getMaxWebApp()?.openLink) {
      try {
        getMaxWebApp()?.openLink?.(
          `${window.location.origin}${window.location.pathname}#/projection/${encodeURIComponent(session.joinCode)}`
        );
      } catch {
        toast.error("MAX не открыл внешний браузер. Попробуйте ещё раз.");
      }
      return;
    }
    const share = screenShare.getSnapshot();
    const channel = share.scope?.sessionId === session.id ? share.localChannelId : null;
    if (!openProjectionWindow(session.joinCode, channel ?? undefined))
      toast.error("Браузер заблокировал окно проектора. Разрешите всплывающие окна для сайта.");
  };
  const openProjectionSetup = () => {
    const path = `/settings/projector?${new URLSearchParams({ joinCode: session.joinCode, courseId, sessionId: session.id })}`;
    const url = `${window.location.origin}${window.location.pathname}#${path}`;
    if (maxEnvironment.isMax && getMaxWebApp()?.openLink) {
      try {
        getMaxWebApp()?.openLink?.(url);
      } catch {
        toast.error("MAX не открыл внешний браузер. Попробуйте ещё раз.");
      }
      return;
    }
    setProjectorOpen(true);
  };
  const projectionCodeMutation = useMutation({
    mutationFn: (show: boolean) => setLiveProjectionCode(courseId, session.id, show),
    onSuccess: onSessionChange,
    onError: () => toast.error("Не удалось обновить код на проекторе. Повторите попытку.")
  });
  const connectionLabel = syncError
    ? "Снимок не обновлён"
    : syncing
      ? connection === "connected"
        ? "Связь есть, сверяем занятие"
        : "Сверяем занятие"
      : connectionCurrent
        ? "Данные обновлены"
        : "Нет связи с сервером";

  return (
    <header className="presenter-topbar">
      <div className="presenter-heading">
        <div className="presenter-title-block">
          <strong>{session.lectureTitle}</strong>
          <div className="presenter-meta" role="status">
            {session.status === "PAUSED" && (
              <span className="badge presenter-status presenter-status--paused">Пауза</span>
            )}
            <SessionGroups groups={session.groups} compact />
            <span className="presenter-header-sync">
              {connectionLabel}
              {!syncing && syncedAt ? ` в ${syncedAt.toLocaleTimeString("ru-RU")}` : ""}
            </span>
          </div>
        </div>
        <span
          className={`badge presenter-status presenter-status--${commandsBlocked ? "offline" : session.status.toLowerCase()}`}
        >
          {commandsBlocked
            ? "Сверяем состояние"
            : session.status === "PAUSED"
              ? "Пауза"
              : "В эфире"}
        </span>
      </div>

      {drawing && (
        <Button
          type="button"
          variant="outline"
          className="presenter-drawing-exit"
          onClick={() => onDrawingChange(false)}
        >
          Готово
        </Button>
      )}

      <div className="presenter-actions">
        {sessionActive && (
          <>
            <span
              className={`presenter-sync presenter-sync--${syncError ? "error" : syncing ? "pending" : connection}`}
              role="status"
            >
              <span aria-hidden="true" />
              {connectionLabel}
              {!syncing && syncedAt && (
                <time dateTime={syncedAt.toISOString()}>
                  {" "}
                  ·{" "}
                  {syncedAt.toLocaleTimeString("ru-RU", {
                    hour: "2-digit",
                    minute: "2-digit",
                    second: "2-digit"
                  })}
                </time>
              )}
              {syncError && (
                <button type="button" onClick={onRefresh}>
                  Повторить
                </button>
              )}
            </span>
            <Button
              className="presenter-connect"
              variant="outline"
              type="button"
              onClick={() => setConnectionOpen(true)}
            >
              <QrCode size={16} />
              Код: {session.joinCode}
            </Button>
            <Button variant="outline" type="button" onClick={openProjection}>
              <Monitor size={16} />
              Проектор
            </Button>
            <Button variant="outline" type="button" onClick={openProjectionSetup}>
              <CircleHelp size={16} />
              Настройка показа
            </Button>

            <Button
              type="button"
              variant="outline"
              size="icon"
              aria-controls="presenter-side"
              aria-expanded={panelOpen}
              onClick={onTogglePanel}
              title={panelOpen ? "Свернуть панель занятия" : "Развернуть панель занятия"}
              aria-label={panelOpen ? "Свернуть панель занятия" : "Развернуть панель занятия"}
            >
              {panelOpen ? <PanelRightClose size={18} /> : <PanelRightOpen size={18} />}
            </Button>
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button variant="outline" className="presenter-menu-trigger" type="button">
                  <Wrench size={16} />
                  Инструменты
                  <ChevronDown size={14} />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end" className="presenter-action-menu">
                <DropdownMenuCheckboxItem
                  checked={drawing}
                  disabled={session.status === "PAUSED" || commandsBlocked}
                  onCheckedChange={(checked) => onDrawingChange(Boolean(checked))}
                >
                  <PenLine />
                  Рисование
                </DropdownMenuCheckboxItem>
                <LectureExportButton
                  menuItem
                  courseId={courseId}
                  deckId={session.deckId}
                  title={session.lectureTitle}
                  annotations={annotations}
                />
                <DropdownMenuSeparator />
                <DropdownMenuLabel>На проекторе</DropdownMenuLabel>
                <DropdownMenuRadioGroup
                  value={showJoinCode ? "code" : "slide"}
                  onValueChange={(value) => projectionCodeMutation.mutate(value === "code")}
                >
                  <DropdownMenuRadioItem
                    value="slide"
                    disabled={commandsBlocked || projectionCodeMutation.isPending}
                  >
                    Слайд лекции
                  </DropdownMenuRadioItem>
                  <DropdownMenuRadioItem
                    value="code"
                    disabled={commandsBlocked || projectionCodeMutation.isPending}
                  >
                    Код подключения
                  </DropdownMenuRadioItem>
                </DropdownMenuRadioGroup>
                <p className="presenter-projection-hint">Слайды переключаются синхронно</p>
              </DropdownMenuContent>
            </DropdownMenu>

            <ScreenShareControls
              courseId={courseId}
              session={session}
              disabled={commandsBlocked}
              onPause={onPause}
              onResume={onResume}
              onSessionChange={onSessionChange}
            />
            {session.status === "PAUSED" ? (
              <Button
                type="button"
                title="Продолжить показ слайдов"
                disabled={resumePending || commandsBlocked}
                onClick={onResume}
              >
                <Play size={16} />
                Продолжить
              </Button>
            ) : (
              <Button
                variant="outline"
                type="button"
                title="Поставить лекцию на паузу"
                disabled={pausePending || commandsBlocked}
                onClick={onPause}
              >
                <Pause size={16} />
                Пауза
              </Button>
            )}
            <div
              className={`presenter-finish-actions${commandsBlocked ? " presenter-finish-actions--retry" : ""}`}
            >
              <ConfirmActionButton
                title="Завершить лекцию?"
                description="Показ на проекторе и у студентов закончится. Данные останутся в итогах занятия. Продолжить это занятие будет нельзя."
                confirmLabel="Завершить"
                variant="destructive"
                disabled={endPending || commandsBlocked}
                onConfirm={() => {
                  if (!commandsBlocked) onEnd();
                }}
              >
                <Square size={16} />
                Завершить
              </ConfirmActionButton>
              {commandsBlocked && (
                <Button type="button" variant="outline" disabled={syncing} onClick={onRefresh}>
                  Повторить сверку
                </Button>
              )}
            </div>
          </>
        )}
      </div>
      {projectorOpen && (
        <ProjectorSetup joinCode={session.joinCode} onClose={closeProjectionSetup} />
      )}
      <Dialog open={connectionOpen} onOpenChange={setConnectionOpen}>
        <DialogContent className="presenter-connection-dialog">
          <DialogHeader>
            <DialogTitle>Подключить студентов</DialogTitle>
            <DialogDescription>
              Покажите QR-код студентам или продиктуйте код занятия.
            </DialogDescription>
          </DialogHeader>
          <strong className="presenter-connection-code">{session.joinCode}</strong>
          {joinUrl ? (
            <>
              <LocalQrCode value={joinUrl} label="Открыть занятие в MAX" />
              <a
                className="presenter-connection-link"
                href={joinUrl}
                target="_blank"
                rel="noreferrer"
              >
                Открыть ссылку для студентов
              </a>
            </>
          ) : (
            <p className="muted">
              Ссылка MAX не настроена. Студенты могут ввести код в приложении.
            </p>
          )}
        </DialogContent>
      </Dialog>
    </header>
  );
}
