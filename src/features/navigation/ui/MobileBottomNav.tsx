import { memo } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import {
  Home2,
  Magnifier,
  MusicLibrary2,
  Settings,
} from "@solar-icons/react";
import { useTranslation } from "@/languages";
import { useModalStore } from "@/features/library";

interface MobileBottomNavProps {
  searchOpen: boolean;
  onSearchToggle: () => void;
}

function MobileBottomNav({
  searchOpen,
  onSearchToggle,
}: MobileBottomNavProps) {
  const location = useLocation();
  const navigate = useNavigate();
  const { t } = useTranslation();
  const openSettings = useModalStore((state) => state.openSettings);
  const closeSearch = useModalStore((state) => state.closeSearch);

  const isHome = !searchOpen && location.pathname === "/";
  const isLibrary =
    !searchOpen && location.pathname.startsWith("/library");

  const items = [
    {
      id: "home",
      label: t("common.home") || "Home",
      active: isHome,
      icon: Home2,
      onClick: () => {
        if (searchOpen) closeSearch();
        navigate("/");
      },
    },
    {
      id: "search",
      label: t("common.search") || "Search",
      active: searchOpen,
      icon: Magnifier,
      onClick: () => {
        onSearchToggle();
      },
    },
    {
      id: "library",
      label: t("common.library") || "Library",
      active: isLibrary,
      icon: MusicLibrary2,
      onClick: () => {
        if (searchOpen) closeSearch();
        navigate("/library");
      },
    },
    {
      id: "settings",
      label: t("settings.title") || "Settings",
      active: false,
      icon: Settings,
      onClick: () => {
        if (searchOpen) closeSearch();
        openSettings();
      },
    },
  ];

  return (
    <nav
      aria-label="Primary"
      className="relative z-[60] flex w-full shrink-0 items-center justify-around border-t border-border-primary bg-bg-surface/95 dark:bg-bg-elevated/95 px-2 pt-1.5"
      style={{ paddingBottom: "max(8px, env(safe-area-inset-bottom))" }}
    >
      {items.map((item) => {
        const Icon = item.icon;
        return (
          <button
            key={item.id}
            type="button"
            onClick={item.onClick}
            className={`flex flex-1 flex-col items-center justify-center gap-0.5 border-0 bg-transparent py-1 transition-colors cursor-pointer ${
              item.active ? "text-text-primary" : "text-text-tertiary"
            }`}
          >
            <Icon size={21} weight={item.active ? "Bold" : "Outline"} />
            <span className="text-[11px] font-medium leading-none truncate max-w-[76px]">
              {item.label}
            </span>
          </button>
        );
      })}
    </nav>
  );
}

export default memo(MobileBottomNav);
