import { NgFor } from '@angular/common';
import { Component, ViewChild } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { StickyBottomScrollDirective } from './sticky-bottom-scroll.directive';

@Component({
  standalone: true,
  imports: [NgFor, StickyBottomScrollDirective],
  template: `
    <div #scroller appStickyBottomScroll
         style="height: 120px; overflow-y: auto; border: 1px solid #ccc;">
      <div *ngFor="let item of items" style="height: 60px;">{{ item }}</div>
    </div>
  `
})
class TestScrollHostComponent {
  items: string[] = ['msg-1', 'msg-2', 'msg-3', 'msg-4'];
  @ViewChild(StickyBottomScrollDirective, { static: true }) directive!: StickyBottomScrollDirective;
}

describe('StickyBottomScrollDirective', () => {
  let fixture: ComponentFixture<TestScrollHostComponent>;
  let host: TestScrollHostComponent;
  let scroller: HTMLElement;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [TestScrollHostComponent]
    }).compileComponents();
    fixture = TestBed.createComponent(TestScrollHostComponent);
    host = fixture.componentInstance;
    fixture.detectChanges();
    scroller = fixture.nativeElement.querySelector('div') as HTMLElement;
    // Start pinned at the bottom.
    scroller.scrollTop = scroller.scrollHeight;
    scroller.dispatchEvent(new Event('scroll'));
  });

  afterEach(() => fixture.destroy());

  it('auto-scrolls to the bottom on DOM mutations when the user left it at the bottom', async () => {
    expect(host.directive.isPinned).toBeTrue();
    const extra = document.createElement('div');
    extra.style.height = '180px';
    extra.textContent = 'streamed chunk';
    scroller.appendChild(extra);
    await new Promise(resolve => setTimeout(resolve, 20));
    const distance = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;
    expect(distance).toBeLessThanOrEqual(2);
    expect(host.directive.isPinned).toBeTrue();
  });

  it('does not yank scroll position when the user scrolled up to read earlier messages', async () => {
    scroller.scrollTop = 0;
    scroller.dispatchEvent(new Event('scroll'));
    expect(host.directive.isPinned).toBeFalse();

    const extra = document.createElement('div');
    extra.style.height = '180px';
    extra.textContent = 'new streamed output';
    scroller.appendChild(extra);
    await new Promise(resolve => setTimeout(resolve, 20));
    expect(scroller.scrollTop).toBe(0);
    expect(host.directive.isPinned).toBeFalse();
  });

  it('resumes auto-scrolling after the user scrolls back to the bottom', async () => {
    scroller.scrollTop = 0;
    scroller.dispatchEvent(new Event('scroll'));
    expect(host.directive.isPinned).toBeFalse();

    scroller.scrollTop = scroller.scrollHeight;
    scroller.dispatchEvent(new Event('scroll'));
    expect(host.directive.isPinned).toBeTrue();

    const extra = document.createElement('div');
    extra.style.height = '200px';
    extra.textContent = 'more streamed output';
    scroller.appendChild(extra);
    await new Promise(resolve => setTimeout(resolve, 20));
    const distance = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;
    expect(distance).toBeLessThanOrEqual(2);
  });

  it('stays pinned and catches up when container height shrinks (e.g. local model bar appears)', async () => {
    expect(host.directive.isPinned).toBeTrue();
    scroller.style.height = '60px';
    await new Promise(resolve => setTimeout(resolve, 40));
    const distance = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;
    expect(distance).toBeLessThanOrEqual(2);
    expect(host.directive.isPinned).toBeTrue();
  });

  it('auto-scrolls when a details element opens via attribute change', async () => {
    const details = document.createElement('details');
    const summary = document.createElement('summary');
    summary.textContent = 'Tool call';
    const body = document.createElement('div');
    body.style.height = '180px';
    body.textContent = 'tool output';
    details.appendChild(summary);
    details.appendChild(body);
    scroller.appendChild(details);
    await new Promise(resolve => setTimeout(resolve, 30));

    details.setAttribute('open', '');
    await new Promise(resolve => setTimeout(resolve, 40));
    const distance = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;
    expect(distance).toBeLessThanOrEqual(2);
    expect(host.directive.isPinned).toBeTrue();
  });

  it('stays pinned across display:none to display:block tab switches', async () => {
    expect(host.directive.isPinned).toBeTrue();
    scroller.style.display = 'none';
    scroller.dispatchEvent(new Event('scroll'));
    await new Promise(resolve => setTimeout(resolve, 30));

    // Append content while hidden, then show again (browsers reset scrollTop to 0).
    const extra = document.createElement('div');
    extra.style.height = '180px';
    extra.textContent = 'streamed while tab hidden';
    scroller.appendChild(extra);
    scroller.style.display = 'block';
    scroller.scrollTop = 0;
    scroller.dispatchEvent(new Event('scroll'));
    await new Promise(resolve => setTimeout(resolve, 40));

    const distance = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;
    expect(distance).toBeLessThanOrEqual(2);
    expect(host.directive.isPinned).toBeTrue();
  });

  it('pinToBottom re-pins after user scrolled up while scrollIfPinned respects unpinned state', async () => {
    scroller.scrollTop = 0;
    scroller.dispatchEvent(new Event('scroll'));
    expect(host.directive.isPinned).toBeFalse();

    host.directive.scrollIfPinned();
    await new Promise(resolve => setTimeout(resolve, 20));
    expect(scroller.scrollTop).toBe(0);
    expect(host.directive.isPinned).toBeFalse();

    host.directive.pinToBottom();
    await new Promise(resolve => setTimeout(resolve, 20));
    const distance = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;
    expect(distance).toBeLessThanOrEqual(2);
    expect(host.directive.isPinned).toBeTrue();
  });

  it('auto-scrolls smoothly as an open thinking details block replaces innerHTML repeatedly', async () => {
    const details = document.createElement('details');
    details.setAttribute('open', '');
    const summary = document.createElement('summary');
    summary.textContent = 'Thinking...';
    const content = document.createElement('div');
    content.className = 'thinking-content';
    details.appendChild(summary);
    details.appendChild(content);
    scroller.appendChild(details);
    await new Promise(resolve => setTimeout(resolve, 20));

    let html = '';
    for (let i = 0; i < 6; i++) {
      html += `<p style="height: 45px; margin: 0;">Thinking line ${i}</p>`;
      content.innerHTML = html;
      await new Promise(resolve => setTimeout(resolve, 25));
      const distance = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;
      expect(distance).toBeLessThanOrEqual(2);
      expect(host.directive.isPinned).toBeTrue();
    }
  });

  it('stays pinned when content temporarily shrinks and then regrows during streaming', async () => {
    const block = document.createElement('div');
    block.style.height = '300px';
    scroller.appendChild(block);
    await new Promise(resolve => setTimeout(resolve, 25));
    expect(host.directive.isPinned).toBeTrue();

    // Simulate status banner disappearing or markdown reflow shrinking height briefly
    block.style.height = '120px';
    scroller.dispatchEvent(new Event('scroll'));
    await new Promise(resolve => setTimeout(resolve, 25));
    expect(host.directive.isPinned).toBeTrue();

    // Streaming thinking resumes and grows past the old height
    block.style.height = '420px';
    await new Promise(resolve => setTimeout(resolve, 25));
    const distance = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;
    expect(distance).toBeLessThanOrEqual(2);
    expect(host.directive.isPinned).toBeTrue();
  });

  it('starts pinned and scrolls to the bottom on initial mount even when content already overflows', async () => {
    const freshFixture = TestBed.createComponent(TestScrollHostComponent);
    try {
      freshFixture.componentInstance.items = Array.from({ length: 12 }, (_, i) => `msg-${i + 1}`);
      freshFixture.detectChanges();
      const freshScroller = freshFixture.nativeElement.querySelector('div') as HTMLElement;
      await new Promise(resolve => setTimeout(resolve, 40));
      expect(freshFixture.componentInstance.directive.isPinned).toBeTrue();
      const distance = freshScroller.scrollHeight - freshScroller.scrollTop - freshScroller.clientHeight;
      expect(distance).toBeLessThanOrEqual(2);
    } finally {
      freshFixture.destroy();
    }
  });
});
