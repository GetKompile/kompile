import { Directive, ElementRef, NgZone, OnDestroy, OnInit } from '@angular/core';

/**
 * Keeps a scrollable chat transcript pinned to the bottom whenever its DOM content
 * or layout grows — including while the host component has detached Angular change
 * detection during high-frequency streaming — as long as the user left the scroll
 * position at (or near) the bottom. Scrolling up immediately unpins; scrolling back
 * to the bottom resumes auto-scroll.
 */
@Directive({
  selector: '[appStickyBottomScroll]',
  standalone: true
})
export class StickyBottomScrollDirective implements OnInit, OnDestroy {
  static readonly BOTTOM_THRESHOLD_PX = 48;

  private pinned = true;
  private wasHidden = false;
  private lastScrollTop = 0;
  private lastMaxScrollTop = 0;
  private settleFramesRemaining = 0;
  private rafId: number | null = null;
  private mutationObserver: MutationObserver | null = null;
  private resizeObserver: ResizeObserver | null = null;
  private readonly observedChildren = new Set<Element>();

  private maxScrollTop(el: HTMLElement): number {
    return Math.max(0, el.scrollHeight - el.clientHeight);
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

    const scrollTop = el.scrollTop;
    const maxScroll = this.maxScrollTop(el);
    const distanceFromBottom = maxScroll - scrollTop;

    if (distanceFromBottom <= StickyBottomScrollDirective.BOTTOM_THRESHOLD_PX) {
      this.pinned = true;
    } else if (this.pinned && (scrollTop >= this.lastScrollTop - 1
        || maxScroll < this.lastMaxScrollTop - 1
        || (this.settleFramesRemaining > 0 && scrollTop === 0 && this.lastScrollTop === 0))) {
      // Content grew, container shrank (e.g. active local-model bar appeared), content briefly
      // shrank (browser clamped scrollTop downward), or a programmatic scroll landed while more
      // content was appended; the user did not scroll upward, so stay pinned and catch up.
      this.scheduleScrollToBottom();
    } else {
      this.pinned = false;
      this.settleFramesRemaining = 0;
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
    this.lastScrollTop = el.scrollTop;
    this.lastMaxScrollTop = this.maxScrollTop(el);
    this.wasHidden = el.clientHeight === 0;
    // A freshly mounted chat transcript always starts pinned to the bottom, even if
    // cached messages already populated scrollHeight > clientHeight before ngOnInit ran.
    this.pinned = true;
    if (!this.wasHidden && this.lastMaxScrollTop > 0) {
      this.settleFramesRemaining = 2;
      this.scrollToBottomNow();
    }

    this.ngZone.runOutsideAngular(() => {
      el.addEventListener('scroll', this.onScroll, { passive: true });

      if (typeof ResizeObserver !== 'undefined') {
        this.resizeObserver = new ResizeObserver(() => {
          if (el.clientHeight === 0) {
            this.wasHidden = true;
            return;
          }
          if (this.wasHidden) {
            this.wasHidden = false;
          }
          if (this.pinned) this.scrollToBottomNow();
        });
        this.resizeObserver.observe(el);
        this.syncObservedChildren();
      }

      if (typeof MutationObserver !== 'undefined') {
        this.mutationObserver = new MutationObserver((records) => {
          if (this.resizeObserver && records.some(r => r.type === 'childList' && r.target === el)) {
            this.syncObservedChildren();
          }
          if (this.pinned) this.scrollToBottomNow();
        });
        this.mutationObserver.observe(el, {
          childList: true,
          subtree: true,
          characterData: true,
          attributes: true,
          attributeFilter: ['open', 'class', 'style']
        });
      }
    });
  }

  ngOnDestroy(): void {
    this.elRef.nativeElement.removeEventListener('scroll', this.onScroll);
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
        this.settleFramesRemaining = 0;
        return;
      }
      const el = this.elRef.nativeElement;
      if (el.clientHeight === 0) {
        this.wasHidden = true;
        return;
      }
      const maxScroll = this.maxScrollTop(el);
      if (maxScroll - el.scrollTop > 1) {
        el.scrollTop = el.scrollHeight;
        this.lastScrollTop = el.scrollTop;
      }
      this.lastMaxScrollTop = this.maxScrollTop(el);
      if (this.settleFramesRemaining > 0) {
        this.settleFramesRemaining--;
        this.scheduleScrollToBottom();
      }
    });
  }
}
