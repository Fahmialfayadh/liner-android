// @vitest-environment jsdom
import React, { useRef } from "react";
import { describe, it, expect, afterEach, vi } from "vitest";
import { createRoot, type Root } from "react-dom/client";
import { act } from "react";
import { useListReorder } from "./useListReorder";

// @ts-expect-error - act support flag in vitest browserless DOM environment
globalThis.IS_REACT_ACT_ENVIRONMENT = true;

const ITEMS = ["a", "b", "c", "d", "e"];

let root: Root | null = null;
let host: HTMLElement | null = null;

afterEach(() => {
  act(() => root?.unmount());
  host?.remove();
  root = null;
  host = null;
});

function renderProbe(
  onReorder: (from: number, to: number, item: string) => void,
) {
  host = document.createElement("div");
  document.body.appendChild(host);
  root = createRoot(host);

  function Probe() {
    const scrollRef = useRef<HTMLDivElement>(null);
    const listRef = useRef<HTMLDivElement>(null);
    const { handleCardGrab } = useListReorder<string>({
      items: ITEMS,
      scrollContainerRef: scrollRef,
      listContainerRef: listRef,
      itemHeight: 68,
      onReorder,
    });
    return (
      <div ref={scrollRef}>
        <div ref={listRef}>
          <div
            data-reorder-item
            data-testid="grab"
            onPointerDown={(e) => handleCardGrab(0, ITEMS[0], e)}
          >
            first
          </div>
        </div>
      </div>
    );
  }

  act(() => root!.render(<Probe />));
}

function pointer(type: string, clientY: number) {
  return new MouseEvent(type, {
    bubbles: true,
    cancelable: true,
    clientX: 10,
    clientY,
  });
}

describe("useListReorder drop commit", () => {
  it("commits the drop from the final finger position even if released before the next frame", () => {
    const onReorder = vi.fn();
    renderProbe(onReorder);

    const grab = host!.querySelector('[data-testid="grab"]')!;
    act(() => {
      grab.dispatchEvent(pointer("pointerdown", 10));
    });
    // drag to the third slot (y=170 with 68px rows) and release immediately,
    // before the coalesced animation frame for the move has run
    act(() => {
      window.dispatchEvent(pointer("pointermove", 170));
      window.dispatchEvent(pointer("pointerup", 170));
    });

    expect(onReorder).toHaveBeenCalledTimes(1);
    expect(onReorder).toHaveBeenCalledWith(0, 2, "a");
  });

  it("does not reorder when the pointer never passed the activation threshold", () => {
    const onReorder = vi.fn();
    renderProbe(onReorder);

    const grab = host!.querySelector('[data-testid="grab"]')!;
    act(() => {
      grab.dispatchEvent(pointer("pointerdown", 10));
      window.dispatchEvent(pointer("pointermove", 12));
      window.dispatchEvent(pointer("pointerup", 12));
    });

    expect(onReorder).not.toHaveBeenCalled();
  });
});
