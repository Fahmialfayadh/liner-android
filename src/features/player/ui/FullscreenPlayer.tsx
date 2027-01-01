import { useCallback, useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import { usePlayerStore } from "../store/playerStore";
import { cn } from "@/shared/lib";
import { Notch } from "@/shared/ui";
import { FullscreenTopNotch } from "./FullscreenTopNotch";
import { LyricsNotchStatus } from "./LyricsNotchStatus";
import { FullscreenFrameGlass } from "./FullscreenFrameGlass";
import { useLyricsStore, LyricsNotchControls } from "@/features/lyrics";
import { AnimatePresence, motion } from "framer-motion";
import { PlayerUiElements } from "./PlayerUiElements";
import { SpeedPitchPicker } from "./SpeedPitchPicker";
import { EqualizerPicker } from "./EqualizerPicker";
import { isEqActive, FLAT_EQ } from "../engine/equalizer";
import { DownLine, CloseLine } from "@mingcute/react";
import { PlaybackSpeed, Sidebar, Tuning2 } from "@solar-icons/react";
import { preloadCoverArt, useCoverSrc } from "@/features/covers";
import KawarpWrapper from "./KawarpWrapper";
import { CanvasLyricsView } from "./CanvasLyricsView";
import { useTranslation } from "@/languages";
import { useSettledLyricsLayout } from "../hooks/useSettledLyricsLayout";
import { isAndroidApp, useIsMobileShell } from "@/shared/platform/runtime";

const KAWARP_FADE_IN_MS = 600;

export interface FullscreenPlayerProps {
  effectsReady?: boolean;
  onClose: () => void;
  onQueueOpen?: () => void;
}

export function FullscreenPlayer({
  effectsReady = true,
  onClose,
  onQueueOpen,
}: FullscreenPlayerProps) {
  const { t } = useTranslation();
  const currentTrack = usePlayerStore((s) => s.currentTrack);
  const nextCoverUrl = usePlayerStore(
    (s) => s.queue[s.currentIndex + 1]?.coverUrl,
  );
  const coverUrl = currentTrack?.coverUrl;
  const kawarpSrc = useCoverSrc(coverUrl);
  const isAndroid = isAndroidApp();
  const isMobile = useIsMobileShell();
  const [mobileTab, setMobileTab] = useState<"player" | "lyrics">("player");
  const [mobileSpeedOpen, setMobileSpeedOpen] = useState(false);
  const [mobileEqOpen, setMobileEqOpen] = useState(false);
  const playbackRate = usePlayerStore((s) => s.playbackRate) ?? 1;
  const pitchSemitones = usePlayerStore((s) => s.pitchSemitones) ?? 0;
  const isReverbEnabled = usePlayerStore((s) => s.isReverbEnabled) ?? false;
  const isEqEnabled = usePlayerStore((s) => s.isEqEnabled) ?? false;
  const eqGains = usePlayerStore((s) => s.eqGains) ?? FLAT_EQ;
  const speedPitchActive =
    Math.abs(playbackRate - 1) > 0.001 ||
    Math.abs(pitchSemitones) > 0.001 ||
    isReverbEnabled;
  const eqActive = isEqActive(isEqEnabled, eqGains);

  useEffect(() => {
    if (!currentTrack) {
      onClose();
    }
  }, [currentTrack, onClose]);

  const {
    braccatoLyrics,
    lyricsLoading,
    lyricsError,
    plainLyrics,
    instrumental,
    availableProviders,
    currentLyricsTrackId,
  } = useLyricsStore();

  const onError = useCallback((err: Error) => {
    console.error("kawarp load error:", err);
  }, []);

  const [kawarpShown, setKawarpShown] = useState(false);
  const onKawarpLoad = useCallback(() => {
    setTimeout(() => setKawarpShown(true), KAWARP_FADE_IN_MS);
  }, []);

  useEffect(() => {
    void preloadCoverArt(coverUrl);
    void preloadCoverArt(nextCoverUrl);
  }, [coverUrl, nextCoverUrl]);

  const currentTrackId = currentTrack?.id;
  const isMatchingTrack = Boolean(
    currentTrackId && currentLyricsTrackId === currentTrackId,
  );
  const hasLyrics = isMatchingTrack && braccatoLyrics.length > 0;
  const isInstrumental =
    isMatchingTrack &&
    !lyricsLoading &&
    !hasLyrics &&
    !lyricsError &&
    (instrumental || plainLyrics === "[INSTRUMENTAL]");
  const isLyricsLoading = !hasLyrics && lyricsLoading;
  const isLyricsMissing = isMatchingTrack && !hasLyrics && !lyricsLoading;
  const hasTrackQuery = Boolean(currentTrack?.title || currentTrack?.artists);
  const showLyricsControls =
    isMatchingTrack &&
    !isLyricsLoading &&
    (hasTrackQuery || availableProviders.length > (hasLyrics ? 0 : 1));
  const showTopNotch = showLyricsControls || isLyricsLoading || isLyricsMissing;
  const isCompactLayout = useSettledLyricsLayout({
    isMatchingTrack,
    lyricsLoading,
    hasLyrics,
  });

  return (
    <div
      data-theme="dark"
      className="dark relative h-full w-full overflow-hidden bg-black text-white"
    >
      <div className="absolute inset-0 overflow-hidden">
        <div
          aria-hidden="true"
          className="absolute inset-0"
          style={{ backgroundColor: "var(--color-bg-primary)" }}
        />
        {(kawarpSrc || coverUrl) && !kawarpShown && (
          <img
            src={kawarpSrc || coverUrl}
            alt=""
            aria-hidden="true"
            draggable={false}
            className="absolute inset-0 h-full w-full object-cover pointer-events-none"
            style={{
              filter: "blur(64px) saturate(1.3)",
              transform: "scale(1.3)",
            }}
          />
        )}
        {effectsReady && !isAndroid ? (
          <KawarpWrapper
            src={kawarpSrc}
            onLoad={onKawarpLoad}
            onError={onError}
          />
        ) : null}
      </div>

      <div className="absolute inset-0 z-[1] bg-black/45" />

      {!isAndroid && <FullscreenFrameGlass />}

      {isMobile ? (
        <div
          className="absolute inset-0 z-10 flex flex-col px-4"
          style={{
            paddingTop: "max(16px, env(safe-area-inset-top))",
            paddingBottom: "max(16px, env(safe-area-inset-bottom))",
          }}
        >
          <div className="flex shrink-0 items-center justify-between pb-2">
            <button
              type="button"
              onClick={onClose}
              aria-label={t("common.close") || "Close"}
              className="flex h-10 w-10 items-center justify-center rounded-full border-0 bg-white/10 text-white cursor-pointer"
            >
              <DownLine size={22} />
            </button>
            {hasLyrics && (
              <div className="flex items-center gap-1 rounded-full bg-white/10 p-1">
                <button
                  type="button"
                  onClick={() => setMobileTab("player")}
                  className={cn(
                    "rounded-full border-0 px-3 py-1 text-xs font-medium cursor-pointer transition-colors",
                    mobileTab === "player"
                      ? "bg-white text-black"
                      : "bg-transparent text-white/75",
                  )}
                >
                  Player
                </button>
                <button
                  type="button"
                  onClick={() => setMobileTab("lyrics")}
                  className={cn(
                    "rounded-full border-0 px-3 py-1 text-xs font-medium cursor-pointer transition-colors",
                    mobileTab === "lyrics"
                      ? "bg-white text-black"
                      : "bg-transparent text-white/75",
                  )}
                >
                  {t("player.lyrics") || "Lyrics"}
                </button>
              </div>
            )}
            <div className="flex items-center gap-1.5">
              {onQueueOpen && (
                <button
                  type="button"
                  onClick={() => {
                    setMobileSpeedOpen(false);
                    setMobileEqOpen(false);
                    onQueueOpen();
                  }}
                  aria-label={t("player.queue")}
                  className="flex h-10 w-10 items-center justify-center rounded-full border-0 bg-white/10 text-white cursor-pointer"
                >
                  <Sidebar size={19} weight="Outline" />
                </button>
              )}
              <button
                type="button"
                onClick={() => {
                  setMobileSpeedOpen(false);
                  setMobileEqOpen((v) => !v);
                }}
                aria-label={t("player.equalizer")}
                className={cn(
                  "relative flex h-10 w-10 items-center justify-center rounded-full border-0 cursor-pointer transition-colors",
                  mobileEqOpen || eqActive
                    ? "bg-white text-black"
                    : "bg-white/10 text-white",
                )}
              >
                <Tuning2 size={19} weight={eqActive ? "Bold" : "Outline"} />
              </button>
              <button
                type="button"
                onClick={() => {
                  setMobileEqOpen(false);
                  setMobileSpeedOpen((v) => !v);
                }}
                aria-label={t("player.speed_pitch")}
                className={cn(
                  "relative flex h-10 items-center justify-center gap-1 rounded-full border-0 px-2.5 cursor-pointer transition-colors",
                  mobileSpeedOpen || speedPitchActive
                    ? "bg-white text-black"
                    : "bg-white/10 text-white",
                )}
              >
                <PlaybackSpeed
                  size={19}
                  weight={speedPitchActive ? "Bold" : "Outline"}
                />
                {Math.abs(playbackRate - 1) > 0.001 && (
                  <span className="text-[11px] font-semibold leading-none">
                    {playbackRate.toFixed(2).replace(/\.?0+$/, "")}x
                  </span>
                )}
              </button>
            </div>
          </div>
          {mobileTab === "lyrics" && hasLyrics ? (
            <div className="relative min-h-0 flex-1 overflow-hidden">
              <CanvasLyricsView lyrics={braccatoLyrics} />
            </div>
          ) : (
            <div className="flex min-h-0 flex-1 flex-col items-center justify-center">
              <PlayerUiElements onClose={onClose} layout="vertical" />
            </div>
          )}

          <AnimatePresence>
            {mobileSpeedOpen && (
              <>
                <motion.div
                  key="mobile-speed-backdrop"
                  initial={{ opacity: 0 }}
                  animate={{ opacity: 1 }}
                  exit={{ opacity: 0 }}
                  transition={{ duration: 0.16 }}
                  className="absolute inset-0 z-30 bg-black/55"
                  onClick={() => setMobileSpeedOpen(false)}
                />
                <motion.div
                  key="mobile-speed-sheet"
                  data-theme="dark"
                  initial={{ y: "100%", opacity: 0.6 }}
                  animate={{ y: 0, opacity: 1 }}
                  exit={{ y: "100%", opacity: 0.6 }}
                  transition={{ duration: 0.22, ease: [0.22, 1, 0.36, 1] }}
                  className="dark absolute inset-x-3 bottom-3 z-40 rounded-[16px] border border-white/12 bg-[#16161a] p-4 shadow-lg"
                  style={{
                    marginBottom: "env(safe-area-inset-bottom)",
                  }}
                >
                  <div className="mb-3 flex items-center justify-between">
                    <span className="text-[14px] font-semibold text-white">
                      {t("player.speed_pitch")}
                    </span>
                    <button
                      type="button"
                      onClick={() => setMobileSpeedOpen(false)}
                      aria-label={t("common.close")}
                      className="flex h-7 w-7 items-center justify-center rounded-full border-0 bg-white/10 text-white/80 cursor-pointer"
                    >
                      <CloseLine size={16} />
                    </button>
                  </div>
                  <SpeedPitchPicker onClose={() => setMobileSpeedOpen(false)} />
                </motion.div>
              </>
            )}
          </AnimatePresence>

          <AnimatePresence>
            {mobileEqOpen && (
              <>
                <motion.div
                  key="mobile-eq-backdrop"
                  initial={{ opacity: 0 }}
                  animate={{ opacity: 1 }}
                  exit={{ opacity: 0 }}
                  transition={{ duration: 0.16 }}
                  className="absolute inset-0 z-30 bg-black/55"
                  onClick={() => setMobileEqOpen(false)}
                />
                <motion.div
                  key="mobile-eq-sheet"
                  data-theme="dark"
                  initial={{ y: "100%", opacity: 0.6 }}
                  animate={{ y: 0, opacity: 1 }}
                  exit={{ y: "100%", opacity: 0.6 }}
                  transition={{ duration: 0.22, ease: [0.22, 1, 0.36, 1] }}
                  className="dark absolute inset-x-3 bottom-3 z-40 max-h-[82vh] overflow-y-auto rounded-[16px] border border-white/12 bg-[#16161a] p-4 shadow-lg"
                  style={{
                    marginBottom: "env(safe-area-inset-bottom)",
                  }}
                >
                  <div className="mb-3 flex items-center justify-between">
                    <span className="text-[14px] font-semibold text-white">
                      {t("player.equalizer")}
                    </span>
                    <button
                      type="button"
                      onClick={() => setMobileEqOpen(false)}
                      aria-label={t("common.close")}
                      className="flex h-7 w-7 items-center justify-center rounded-full border-0 bg-white/10 text-white/80 cursor-pointer"
                    >
                      <CloseLine size={16} />
                    </button>
                  </div>
                  <EqualizerPicker />
                </motion.div>
              </>
            )}
          </AnimatePresence>
        </div>
      ) : (
      <div className="absolute inset-1.5 z-10 flex">
        <div className="flex-1 flex flex-col items-center justify-center gap-5">
          <PlayerUiElements
            onClose={onClose}
            layout={isCompactLayout ? "horizontal" : "vertical"}
          />
        </div>

        <div
          className={cn(
            "h-full min-h-0 flex flex-col relative overflow-hidden",
            isCompactLayout ? "grow-0 basis-0 px-0" : "grow basis-0 pl-2 pr-6",
          )}
        >
          <div
            className="flex-1 min-h-0 relative w-full h-full"
            style={{
              display: hasLyrics ? "flex" : "none",
            }}
          >
            <AnimatePresence initial={false}>
              {hasLyrics && (
                <motion.div
                  key={`lyrics-${currentTrackId}`}
                  initial={{ opacity: 0 }}
                  animate={{ opacity: 1 }}
                  exit={{ opacity: 0, pointerEvents: "none" }}
                  transition={{ duration: 0.22, ease: "easeInOut" }}
                  className="absolute inset-0 flex flex-col"
                >
                  <CanvasLyricsView lyrics={braccatoLyrics} />
                </motion.div>
              )}
            </AnimatePresence>
          </div>
        </div>
      </div>
      )}

      {!isMobile && (
      <div className="absolute top-1.5 left-1/2 z-30 flex -translate-x-1/2 justify-center pointer-events-none">
        <AnimatePresence>
          {showTopNotch && (
            <motion.div
              key="top-notch"
              initial={{ opacity: 0, y: -12 }}
              animate={{
                opacity: 1,
                y: 0,
                transition: { duration: 0.4, ease: [0.32, 0.72, 0, 1] },
              }}
              exit={{
                opacity: 0,
                y: -12,
                transition: { duration: 0.24, ease: [0.4, 0, 0.2, 1] },
              }}
            >
              <FullscreenTopNotch>
                {showLyricsControls && (
                  <LyricsNotchControls hasLyrics={hasLyrics} />
                )}
                {isLyricsLoading && <LyricsNotchStatus kind="loading" />}
                {isLyricsMissing && (
                  <LyricsNotchStatus
                    kind={isInstrumental ? "instrumental" : "missing"}
                  />
                )}
              </FullscreenTopNotch>
            </motion.div>
          )}
        </AnimatePresence>
      </div>
      )}

      {!isMobile && (
      <div className="absolute top-1.5 left-1.5 z-30">
        <Notch align="start" tone="glass" blur>
          <button
            type="button"
            aria-label={t("player.close_fullscreen")}
            onClick={onClose}
            data-no-window-drag
            className="inline-flex h-[26px] w-[26px] cursor-pointer items-center justify-center rounded-control border-none bg-transparent text-white/70 transition-colors select-none hover:bg-white/10 hover:text-white active:scale-95"
          >
            <DownLine size={16} />
          </button>
        </Notch>
      </div>
      )}
    </div>
  );
}

export default function PlayerPage() {
  const navigate = useNavigate();
  return <FullscreenPlayer onClose={() => navigate(-1)} />;
}
