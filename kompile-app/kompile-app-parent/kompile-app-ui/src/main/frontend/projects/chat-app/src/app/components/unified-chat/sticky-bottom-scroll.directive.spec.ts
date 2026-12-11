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
});
