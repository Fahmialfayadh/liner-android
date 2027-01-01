import { act } from "react";
import { describe, it, expect, afterEach, vi } from "vitest";
import { createRoot, type Root } from "react-dom/client";

vi.mock("@/shared/ui/DropdownMenu", () => ({ default: () => null }));
vi.mock("@/languages", () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock("@/features/artist", () => ({
  ArtistLink: ({ name }: { name?: string }) => <span>{name}</span>,
}));
vi.mock("@/features/covers/ui/CoverImage", () => ({ default: () => null }));
vi.mock("@/features/covers/lib/coverArt", () => ({ isCoverReady: () => true }));

import SongCard from "./SongCard";

// @ts-expect-error - act support flag in vitest browserless DOM environment
globalThis.IS_REACT_ACT_ENVIRONMENT = true;

let root: Root | null = null;
let host: HTMLElement | null = null;

function badgeShown(props: { id: string; showSource?: boolean }): boolean {
  host = document.createElement("div");
  document.body.appendChild(host);
  root = createRoot(host);
  act(() =>
    root!.render(
      <SongCard title="4 Raws" artists="EsDeeKid" coverUrl="" {...props} />,
    ),
  );
  return host.querySelector('[aria-label="SoundCloud"]') !== null;
}

afterEach(() => {
  act(() => root?.unmount());
  host?.remove();
  root = null;
  host = null;
});

describe("SongCard reorder handle", () => {
  function renderCard(onGrabStart: () => void, showReorderHandle = true) {
    host = document.createElement("div");
    document.body.appendChild(host);
    root = createRoot(host);
    act(() =>
      root!.render(
        <SongCard
          title="Song"
          artists="Artist"
          coverUrl=""
          showReorderHandle={showReorderHandle}
          onGrabStart={onGrabStart}
        />,
      ),
    );
  }

  function pointerDownOn(el: Element, pointerType: string) {
    const ev = new MouseEvent("pointerdown", {
      bubbles: true,
      cancelable: true,
      clientX: 120,
      clientY: 120,
    });
    Object.defineProperty(ev, "pointerType", { value: pointerType });
    act(() => {
      el.dispatchEvent(ev);
    });
  }

  it("renders a touch-none handle only when asked", () => {
    renderCard(() => true);
    const handle = host!.querySelector("[data-drag-handle]");
    expect(handle).not.toBeNull();
    expect(handle!.className).toContain("touch-none");
  });

  it("does not render the handle by default", () => {
    renderCard(() => true, false);
    expect(host!.querySelector("[data-drag-handle]")).toBeNull();
  });

  it("starts a touch drag from the handle, not from the row", () => {
    const onGrabStart = vi.fn();
    renderCard(onGrabStart);
    pointerDownOn(host!.querySelector("h3")!, "touch");
    expect(onGrabStart).not.toHaveBeenCalled();
    pointerDownOn(host!.querySelector("[data-drag-handle]")!, "touch");
    expect(onGrabStart).toHaveBeenCalledTimes(1);
  });

  it("keeps whole-row drag for mouse pointers", () => {
    const onGrabStart = vi.fn();
    renderCard(onGrabStart);
    pointerDownOn(host!.querySelector("h3")!, "mouse");
    expect(onGrabStart).toHaveBeenCalledTimes(1);
  });
});

describe("SongCard source badge", () => {
  it("shows the SoundCloud icon only when a list asks for it", () => {
    expect(badgeShown({ id: "sc:2116580628", showSource: true })).toBe(true);
  });

  it("stays off by default, so queues, playlists and the rest never show it", () => {
    expect(badgeShown({ id: "sc:2116580628" })).toBe(false);
  });

  it("never marks a YouTube track, even where it is asked for", () => {
    expect(badgeShown({ id: "gt_Oe2yGE4o", showSource: true })).toBe(false);
  });
});
