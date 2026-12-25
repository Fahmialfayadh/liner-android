import { memo } from "react";
import { CheckLine } from "@mingcute/react";
import { LuDownload } from "react-icons/lu";
import Button from "@/shared/ui/Button";
import { HERO_BUTTON_CLASS, HERO_GLASS_BUTTON_CLASS } from "@/shared/ui";
import { useTranslation } from "@/languages";
import type { Track } from "@/shared/types";
import {
  cancelCollectionCache,
  downloadCollectionToCache,
  useCacheBatch,
  useCollectionCacheStatus,
} from "../store/cacheDownloadStore";

export interface CacheCollectionButtonProps {
  batchKey: string;
  title: string;
  tracks: Track[];
}

export const CacheCollectionButton = memo(function CacheCollectionButton({
  batchKey,
  title,
  tracks,
}: CacheCollectionButtonProps) {
  const { t } = useTranslation();
  const batch = useCacheBatch(batchKey);
  const { cacheableCount, allCached } = useCollectionCacheStatus(tracks);

  if (cacheableCount === 0 && !batch) return null;

  if (batch) {
    return (
      <Button
        variant="secondary"
        onClick={() => cancelCollectionCache(batchKey)}
        aria-label={t("common.cancel")}
        className={`${HERO_BUTTON_CLASS} ${HERO_GLASS_BUTTON_CLASS} px-[16px] text-text-primary`}
      >
        <span className="h-[15px] w-[15px] shrink-0 rounded-full border-[2px] border-current border-t-transparent animate-spin" />
        <span className="tabular-nums text-[13px] font-medium">
          {batch.completed}/{batch.total}
        </span>
      </Button>
    );
  }

  return (
    <Button
      variant="secondary"
      onClick={() => {
        if (!allCached) {
          void downloadCollectionToCache(batchKey, title, tracks);
        }
      }}
      disabled={allCached}
      aria-label={
        allCached ? t("common.all_cached") : t("common.download_to_cache")
      }
      className={`${HERO_BUTTON_CLASS} ${HERO_GLASS_BUTTON_CLASS} !w-[52px] !p-0 text-text-primary`}
    >
      {allCached ? (
        <CheckLine size={18} className="text-accent-brand-text" />
      ) : (
        <LuDownload size={18} />
      )}
    </Button>
  );
});

export default CacheCollectionButton;
