import { TestBed } from '@angular/core/testing';
import { ToolUseEvent } from '../models/api-models';
import { MarkdownRendererService } from './markdown-renderer.service';

describe('MarkdownRendererService inline tool screenshots and click crosshair', () => {
  let renderer: MarkdownRendererService;

  beforeEach(() => {
    TestBed.configureTestingModule({});
    renderer = TestBed.inject(MarkdownRendererService);
  });

  it('extracts safe data:image/ screenshots with pixel click crosshair percentages', () => {
    const event: ToolUseEvent = {
      tool: 'computer',
      input: JSON.stringify({ action: 'click', x: 640, y: 360 }),
      status: 'completed',
      ok: true,
      detail: {
        displayName: 'Computer',
        images: [
          {
            mimeType: 'image/png',
            dataUrl: 'data:image/png;base64,iVBORw0KGgo=',
            path: 'screenshot.png',
            width: 1280,
            height: 720
          }
        ]
      }
    };

    const view = renderer.renderToolCall(event, false);
    expect(view.images?.length).toBe(1);
    const shot = view.images![0];
    expect(shot.dataUrl).toBe('data:image/png;base64,iVBORw0KGgo=');
    expect(shot.width).toBe(1280);
    expect(shot.height).toBe(720);
    expect(shot.crosshair).toEqual({ xPct: 50, yPct: 50, label: '(640, 360)' });
  });

  it('maps normalized-1000 click coordinates to percentage crosshair even without pixel dimensions', () => {
    const event: ToolUseEvent = {
      tool: 'computer',
      input: JSON.stringify({ action: 'click', x: 250, y: 750, coordMode: 'normalized-1000' }),
      status: 'completed',
      ok: true,
      detail: {
        displayName: 'Computer',
        images: [
          {
            mimeType: 'image/jpeg',
            dataUrl: 'data:image/jpeg;base64,/9j/4AAQ'
          }
        ]
      }
    };

    const view = renderer.renderToolCall(event, false);
    expect(view.images?.length).toBe(1);
    expect(view.images![0].crosshair).toEqual({ xPct: 25, yPct: 75, label: '(250, 750)' });
  });

  it('rejects non-data:image URLs and omits images while tool is still running', () => {
    const unsafeEvent: ToolUseEvent = {
      tool: 'browser',
      input: JSON.stringify({ action: 'snapshot' }),
      status: 'completed',
      ok: true,
      detail: {
        displayName: 'Browser',
        images: [
          { mimeType: 'text/html', dataUrl: 'javascript:alert(1)' },
          { mimeType: 'image/png', dataUrl: 'https://evil.example/tracker.png' }
        ]
      }
    };
    expect(renderer.renderToolCall(unsafeEvent, false).images).toBeUndefined();

    const runningEvent: ToolUseEvent = {
      tool: 'computer',
      input: JSON.stringify({ action: 'screenshot' }),
      status: 'started',
      detail: {
        displayName: 'Computer',
        images: [{ mimeType: 'image/png', dataUrl: 'data:image/png;base64,iVBORw0KGgo=' }]
      }
    };
    expect(renderer.renderToolCall(runningEvent, true).images).toBeUndefined();
  });
});
