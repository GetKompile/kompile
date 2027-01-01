import { Directive, ElementRef, Input, NgZone, OnDestroy, OnInit } from '@angular/core';

/**
 * Keeps a scrollable chat transcript or intra-turn viewport pinned to the bottom
 * whenever its DOM content or layout grows — including while the host component has
 * detached Angular change detection during high-frequency streaming — as long as the
 * user left the scroll position at (or near) the bottom. Scrolling up immediately
 * unpins; scrolling back to the bottom resumes auto-scroll.
 */
@Directive({
  selector: '[appStickyBottomScroll]',
  standalone: true
})
export class StickyBottomScrollDirective implements OnInit, OnDestroy {
  static readonly BOTTOM_THRESHOLD_PX = 48;

  private _startPinned = true;
  private _startPinnedInput: boolean | null = null;
  private initialized = false;
  private pinned = true;
  private wasHidden = false;
  private lastScrollTop = 0;
  private lastMaxScrollTop = 0;
  private settleFramesRemaining = 0;
  private mutationGracePending = false;
  private userUpwardIntent = false;
  private intentClearTimer: ReturnType<typeof setTimeout> | null = null;
  private lastTouchY: number | null = null;
  private rafId: number | null = null;
  private mutationObserver: MutationObserver | null = null;
  private resizeObserver: ResizeObserver | null = null;
  private readonly observedChildren = new Set<Element>();

  /**
   * Whether the container starts pinned to the bottom on initial mount (default true).
   * Set to false for historical inner turn boxes so they open at the top, while still
   * pinning automatically if they become active or once the user scrolls to their bottom.
   * Also honors the `data-sticky-start-pinned="false"` attribute so host templates without
   * direct directive property bindings work cleanly in isolated unit tests.
   */
  @Input()
  set stickyStartPinned(value: boolean) {
    this._startPinnedInput = value !== false;
    this.applyStartPinned(this._startPinnedInput);
  }

  get stickyStartPinned(): boolean {
    return this._startPinned;
  }

  private resolveStartPinned(el: HTMLElement): boolean {
    if (this._startPinnedInput !== null) return this._startPinnedInput;
    return el.getAttribute('data-sticky-start-pinned') !== 'false';
  }

  private applyStartPinned(next: boolean): void {
    const prev = this._startPinned;
    this._startPinned = next;
    if (this.initialized && !prev && next) {
      const el = this.elRef.nativeElement;
      const maxScroll = this.maxScrollTop(el);
      if (el.clientHeight === 0 || maxScroll === 0
          || (maxScroll - el.scrollTop) <= StickyBottomScrollDirective.BOTTOM_THRESHOLD_PX) {
        this.pinned = true;
        this.userUpwardIntent = false;
        if (el.clientHeight > 0 && maxScroll > 0) {
          this.settleFramesRemaining = 2;
          this.scrollToBottomNow();
        }
      }
    }
  }

  private maxScrollTop(el: HTMLElement): number {
    return Math.max(0, el.scrollHeight - el.clientHeight);
  }

  private clearMutationGrace(): void {
    this.mutationGracePending = false;
    this.settleFramesRemaining = 0;
  }

  private clearUserUpwardIntent(): void {
    this.userUpwardIntent = false;
    if (this.intentClearTimer !== null) {
      clearTimeout(this.intentClearTimer);
      this.intentClearTimer = null;
    }
  }

  private markUserUpwardIntent(): void {
    this.userUpwardIntent = true;
    this.clearMutationGrace();
    if (this.intentClearTimer !== null) {
      clearTimeout(this.intentClearTimer);
    }
    this.intentClearTimer = setTimeout(() => {
      this.intentClearTimer = null;
      this.userUpwardIntent = false;
    }, 150);
  }

  private hasScrollableUpwardDescendant(target: EventTarget | null): boolean {
    const host = this.elRef.nativeElement;
    let node = target instanceof Element ? target : null;
    while (node && node !== host) {
      if (node instanceof HTMLElement
          && node.scrollTop > 0
          && node.scrollHeight > node.clientHeight) {
        const overflowY = typeof getComputedStyle === 'function' ? getComputedStyle(node).overflowY : '';
        if (overflowY === 'auto' || overflowY === 'scroll' || overflowY === 'overlay') {
          return true;
        }
      }
      node = node.parentElement;
    }
    return false;
  }

  private readonly onWheel = (event: WheelEvent): void => {
    if (event.deltaY < 0 && !this.hasScrollableUpwardDescendant(event.target)) {
      this.markUserUpwardIntent();
    }
  };

  private readonly onTouchStart = (event: TouchEvent): void => {
    if (event.touches.length > 0) {
      this.lastTouchY = event.touches[0].clientY;
    }
  };

  private readonly onTouchMove = (event: TouchEvent): void => {
    if (event.touches.length > 0 && this.lastTouchY !== null) {
      const y = event.touches[0].clientY;
      // Dragging downward scrolls the viewport upward toward older content.
      if (y > this.lastTouchY + 2 && !this.hasScrollableUpwardDescendant(event.target)) {
        this.markUserUpwardIntent();
      }
      this.lastTouchY = y;
    }
  };

  private readonly onTouchEnd = (): void => {
    this.lastTouchY = null;
  };

  private readonly onPointerDown = (event: PointerEvent): void => {
    if (!this.hasScrollableUpwardDescendant(event.target)) {
      this.clearMutationGrace();
    }
  };

  private readonly onKeyDown = (event: KeyboardEvent): void => {
    if ((event.key === 'ArrowUp' || event.key === 'PageUp' || event.key === 'Home')
        && !this.hasScrollableUpwardDescendant(event.target)) {
      this.markUserUpwardIntent();
    }
  };

  private handleMutations(records: MutationRecord[], scrollNow: boolean): void {
    const el = this.elRef.nativeElement;
    if (this.resizeObserver && records.some(r => r.type === 'childList' && r.target === el)) {
      this.syncObservedChildren();
    }
    if (records.some(r => r.type === 'attributes' && r.target === el && r.attributeName === 'data-sticky-start-pinned')) {
      this.applyStartPinned(this.resolveStartPinned(el));
    }
    if (this.pinned && !this.userUpwardIntent) {
      this.mutationGracePending = true;
      if (scrollNow) {
        this.scrollToBottomNow();
      }
    }
  }

  private readonly onScroll = (): void => {
    const el = this.elRef.nativeElement;
    // Ignore scroll events while the container is hidden (e.g. inactive workspace tab display:none).
    if (el.clientHeight === 0) {
      this.wasHidden = true;
      return;
    }
    // Restoring visibility from display:none resets scrollTop to 0 in browsers; snap back if pinned.
    if (this.wasHidden) {
      this.wasHidden = false;
      if (this.pinned) {
        this.scrollToBottomNow();
        return;
      }
    }

    // Synchronously drain pending DOM mutations before evaluating scroll direction so a
    // browser-clamped scroll event from innerHTML swap / reflow cannot falsely unpin before
    // the MutationObserver microtask runs.
    if (this.mutationObserver) {
      const pendingMutations = this.mutationObserver.takeRecords();
      if (pendingMutations.length > 0) {
        this.handleMutations(pendingMutations, false);
      }
    }

    const scrollTop = el.scrollTop;
    const maxScroll = this.maxScrollTop(el);
    const distanceFromBottom = maxScroll - scrollTop;

    if (distanceFromBottom <= StickyBottomScrollDirective.BOTTOM_THRESHOLD_PX) {
      this.pinned = true;
      this.mutationGracePending = false;
      this.clearUserUpwardIntent();
    } else if (this.pinned && !this.userUpwardIntent && (this.mutationGracePending
        || scrollTop >= this.lastScrollTop - 1
        || maxScroll < this.lastMaxScrollTop - 1
        || (this.settleFramesRemaining > 0 && scrollTop === 0 && this.lastScrollTop === 0))) {
      // Content grew, mutated/reflowed (e.g. innerHTML replacement or transient shrink-then-grow),
      // container shrank (e.g. active local-model bar appeared), content briefly shrank (browser
      // clamped scrollTop downward), or a programmatic scroll landed while more content was
      // appended; the user did not scroll upward, so stay pinned and catch up.
      this.scheduleScrollToBottom();
    } else {
      this.pinned = false;
      this.clearUserUpwardIntent();
      this.clearMutationGrace();
    }
    this.lastScrollTop = scrollTop;
    this.lastMaxScrollTop = maxScroll;
  };

  constructor(
    private readonly elRef: ElementRef<HTMLElement>,
    private readonly ngZone: NgZone
  ) {}

  ngOnInit(): void {
    const el = this.elRef.nativeElement;
    this.initialized = true;
    this._startPinned = this.resolveStartPinned(el);
    this.lastScrollTop = el.scrollTop;
    this.lastMaxScrollTop = this.maxScrollTop(el);
    this.wasHidden = el.clientHeight === 0;
    if (this._startPinned) {
      // A freshly mounted chat transcript or active turn always starts pinned to the bottom,
      // even if cached messages already populated scrollHeight > clientHeight before ngOnInit ran.
      this.pinned = true;
      if (!this.wasHidden && this.lastMaxScrollTop > 0) {
        this.settleFramesRemaining = 2;
        this.scrollToBottomNow();
      }
    } else {
      // Non-active inner turn boxes open at the top unless already scrolled to the bottom.
      this.pinned = !this.wasHidden
        && this.lastMaxScrollTop > 0
        && (this.lastMaxScrollTop - el.scrollTop) <= StickyBottomScrollDirective.BOTTOM_THRESHOLD_PX;
    }

    this.ngZone.runOutsideAngular(() => {
      el.addEventListener('scroll', this.onScroll, { passive: true });
      el.addEventListener('wheel', this.onWheel, { passive: true });
      el.addEventListener('touchstart', this.onTouchStart, { passive: true });
      el.addEventListener('touchmove', this.onTouchMove, { passive: true });
      el.addEventListener('touchend', this.onTouchEnd, { passive: true });
      el.addEventListener('pointerdown', this.onPointerDown, { passive: true });
      el.addEventListener('keydown', this.onKeyDown, { passive: true });

      if (typeof ResizeObserver !== 'undefined') {
        this.resizeObserver = new ResizeObserver(() => {
          if (el.clientHeight === 0) {
            this.wasHidden = true;
            return;
          }
          if (this.wasHidden) {
            this.wasHidden = false;
          }
          if (this.pinned && !this.userUpwardIntent) {
            this.mutationGracePending = true;
            this.scrollToBottomNow();
          }
        });
        this.resizeObserver.observe(el);
        this.syncObservedChildren();
      }

      if (typeof MutationObserver !== 'undefined') {
        this.mutationObserver = new MutationObserver((records) => {
          this.handleMutations(records, true);
        });
        this.mutationObserver.observe(el, {
          childList: true,
          subtree: true,
          characterData: true,
          attributes: true,
          attributeFilter: ['open', 'class', 'style', 'data-sticky-start-pinned']
        });
      }
    });
  }

  ngOnDestroy(): void {
    const el = this.elRef.nativeElement;
    el.removeEventListener('scroll', this.onScroll);
    el.removeEventListener('wheel', this.onWheel);
    el.removeEventListener('touchstart', this.onTouchStart);
    el.removeEventListener('touchmove', this.onTouchMove);
    el.removeEventListener('touchend', this.onTouchEnd);
    el.removeEventListener('pointerdown', this.onPointerDown);
    el.removeEventListener('keydown', this.onKeyDown);
    this.clearUserUpwardIntent();
    this.mutationObserver?.disconnect();
    this.mutationObserver = null;
    this.resizeObserver?.disconnect();
    this.resizeObserver = null;
    this.observedChildren.clear();
    if (this.rafId !== null && typeof cancelAnimationFrame === 'function') {
      cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
  }

  get isPinned(): boolean {
    return this.pinned;
  }

  /** Explicitly re-pin and jump to the bottom (e.g. user sent a message or switched sessions). */
  pinToBottom(): void {
    this.pinned = true;
    this.clearUserUpwardIntent();
    this.settleFramesRemaining = 2;
    this.scrollToBottomNow();
  }

  /** Follow the bottom only if the user left the viewport pinned there. */
  scrollIfPinned(): void {
    if (this.pinned) this.scrollToBottomNow();
  }

  private syncObservedChildren(): void {
    const observer = this.resizeObserver;
    if (!observer) return;
    const el = this.elRef.nativeElement;
    const current = new Set<Element>(Array.from(el.children));
    for (const child of Array.from(this.observedChildren)) {
      if (!current.has(child)) {
        observer.unobserve(child);
        this.observedChildren.delete(child);
      }
    }
    for (const child of current) {
      if (!this.observedChildren.has(child)) {
        observer.observe(child);
        this.observedChildren.add(child);
      }
    }
  }

  private scrollToBottomNow(): void {
    const el = this.elRef.nativeElement;
    if (el.clientHeight === 0) {
      this.wasHidden = true;
      return;
    }
    if (el.scrollHeight <= el.clientHeight) {
      this.lastScrollTop = el.scrollTop;
      this.lastMaxScrollTop = 0;
      this.scheduleScrollToBottom();
      return;
    }
    el.scrollTop = el.scrollHeight;
    this.lastScrollTop = el.scrollTop;
    this.lastMaxScrollTop = this.maxScrollTop(el);
    this.scheduleScrollToBottom();
  }

  private scheduleScrollToBottom(): void {
    if (typeof requestAnimationFrame !== 'function' || this.rafId !== null) return;
    this.rafId = requestAnimationFrame(() => {
      this.rafId = null;
      if (!this.pinned) {
        this.clearMutationGrace();
        return;
      }
      const el = this.elRef.nativeElement;
      if (el.clientHeight === 0) {
        this.wasHidden = true;
        return;
      }
      const maxScroll = this.maxScrollTop(el);
      const neededCatchUp = (maxScroll - el.scrollTop) > 1;
      if (neededCatchUp) {
        el.scrollTop = el.scrollHeight;
        this.lastScrollTop = el.scrollTop;
      }
      this.lastMaxScrollTop = this.maxScrollTop(el);
      if (this.settleFramesRemaining > 0) {
        this.settleFramesRemaining--;
        this.scheduleScrollToBottom();
      } else if (neededCatchUp) {
        this.scheduleScrollToBottom();
      } else {
        this.mutationGracePending = false;
      }
    });
  }
}
