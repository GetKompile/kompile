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
  private programmaticScroll = false;
  private lastScrollTop = 0;
  private rafId: number | null = null;
  private mutationObserver: MutationObserver | null = null;
  private resizeObserver: ResizeObserver | null = null;

  private readonly onScroll = (): void => {
    const el = this.elRef.nativeElement;
    const scrollTop = el.scrollTop;
    const distanceFromBottom = el.scrollHeight - scrollTop - el.clientHeight;

    if (distanceFromBottom <= StickyBottomScrollDirective.BOTTOM_THRESHOLD_PX) {
      this.pinned = true;
      this.programmaticScroll = false;
    } else if (this.programmaticScroll && scrollTop >= this.lastScrollTop) {
      // Programmatic scroll landed while more content was already appended; stay pinned and catch up.
      this.programmaticScroll = false;
      this.scheduleScrollToBottom();
    } else {
      this.programmaticScroll = false;
      this.pinned = false;
    }
    this.lastScrollTop = scrollTop;
  };

  constructor(
    private readonly elRef: ElementRef<HTMLElement>,
    private readonly ngZone: NgZone
  ) {}

  ngOnInit(): void {
    const el = this.elRef.nativeElement;
    this.lastScrollTop = el.scrollTop;
    this.pinned = (el.scrollHeight - el.scrollTop - el.clientHeight) <= StickyBottomScrollDirective.BOTTOM_THRESHOLD_PX;

    this.ngZone.runOutsideAngular(() => {
      el.addEventListener('scroll', this.onScroll, { passive: true });

      if (typeof MutationObserver !== 'undefined') {
        this.mutationObserver = new MutationObserver(() => {
          if (this.pinned) this.scrollToBottomNow();
        });
        this.mutationObserver.observe(el, {
          childList: true,
          subtree: true,
          characterData: true
        });
      }

      if (typeof ResizeObserver !== 'undefined') {
        this.resizeObserver = new ResizeObserver(() => {
          if (this.pinned) this.scrollToBottomNow();
        });
        this.resizeObserver.observe(el);
      }
    });
  }

  ngOnDestroy(): void {
    this.elRef.nativeElement.removeEventListener('scroll', this.onScroll);
    this.mutationObserver?.disconnect();
    this.mutationObserver = null;
    this.resizeObserver?.disconnect();
    this.resizeObserver = null;
    if (this.rafId !== null && typeof cancelAnimationFrame === 'function') {
      cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
  }

  get isPinned(): boolean {
    return this.pinned;
  }

  private scrollToBottomNow(): void {
    const el = this.elRef.nativeElement;
    if (el.scrollHeight <= el.clientHeight) return;
    this.programmaticScroll = true;
    el.scrollTop = el.scrollHeight;
    this.lastScrollTop = el.scrollTop;
    this.scheduleScrollToBottom();
  }

  private scheduleScrollToBottom(): void {
    if (typeof requestAnimationFrame !== 'function' || this.rafId !== null) return;
    this.rafId = requestAnimationFrame(() => {
      this.rafId = null;
      if (!this.pinned) return;
      const el = this.elRef.nativeElement;
      if (el.scrollHeight - el.scrollTop - el.clientHeight > 1) {
        this.programmaticScroll = true;
        el.scrollTop = el.scrollHeight;
        this.lastScrollTop = el.scrollTop;
      }
    });
  }
}
