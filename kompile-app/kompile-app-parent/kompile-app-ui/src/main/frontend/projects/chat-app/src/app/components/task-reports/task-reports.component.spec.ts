import { ComponentFixture, TestBed } from '@angular/core/testing';
import { SimpleChange } from '@angular/core';
import { Observable, Subject } from 'rxjs';
import { TASK_REPORT_COMMANDS, TaskReportsComponent, TimelineFollowUpdate, sessionTasks, timelineHasOlder }
  from './task-reports.component';

describe('TaskReportsComponent', () => {
  let fixture: ComponentFixture<TaskReportsComponent>;
  let component: TaskReportsComponent;
  let dispatched: string[];

  beforeEach(() => {
    TestBed.configureTestingModule({ imports: [TaskReportsComponent] });
    fixture = TestBed.createComponent(TaskReportsComponent);
    component = fixture.componentInstance;
    dispatched = [];
    component.dispatch.subscribe(command => dispatched.push(command));
    fixture.detectChanges();
  });

  function answer(command: string, ok: boolean, text: string, data: unknown = null): void {
    component.outcome = { command, ok, text, data };
    component.ngOnChanges({ outcome: new SimpleChange(null, component.outcome, false) });
    fixture.detectChanges();
  }

  const el = (selector: string) => fixture.nativeElement.querySelector(selector) as HTMLElement | null;

  it('loads tasks from structured data and offers edits that match each status', () => {
    (el('[data-testid="tasks-refresh"]') as HTMLButtonElement).click();
    expect(dispatched).toEqual(['/todos']);
    answer('todos', true, 'Tasks [1/3]', { menu: 'todos', filter: '', items: [
      { id: '1', subject: 'Ship it', status: 'in_progress', priority: 'high' },
      { id: '2', subject: 'Docs', status: 'completed' },
      { id: '3', subject: 'Idea', status: 'cancelled' }] });
    const rows = fixture.nativeElement.querySelectorAll('[data-task-id]');
    expect(rows.length).toBe(3);
    const actions = (id: string) => Array.from(el(`[data-task-id="${id}"]`)!.querySelectorAll('button'))
      .map(button => button.getAttribute('data-action'));
    expect(actions('1')).toEqual(['done', 'cancel']);
    expect(actions('2')).toEqual(['reopen']);
    expect(actions('3')).toEqual(['done', 'reopen']);
    expect(el('[data-testid="task-reports-text"]')).toBeNull();
    (el('[data-task-id="1"] [data-action="done"]') as HTMLButtonElement).click();
    expect(dispatched).toEqual(['/todos', '/todos done 1']);
  });

  it('shows report text, refusals, and blocks a second request while one is pending', () => {
    (el('[data-testid="reports-subagents"]') as HTMLButtonElement).click();
    (el('[data-testid="reports-latest"]') as HTMLButtonElement).click();
    expect(dispatched).toEqual(['/progress-reports-subagents 3']);
    answer('progress-reports-subagents', true, 'No subagent progress reports in the current session.');
    expect(el('[data-testid="task-reports-text"]')!.textContent).toContain('No subagent progress reports');
    component.run('/todos cancel 9');
    answer('todos', false, 'Permission denied: todowrite');
    expect(el('[data-testid="task-reports-error"]')!.textContent).toContain('Permission denied');
  });

  it('pages the activity timeline and offers Older only while the CLI reports an older page', () => {
    expect(TASK_REPORT_COMMANDS).toContain('timeline');
    const older = el('[data-testid="timeline-older"]') as HTMLButtonElement;
    expect(older.disabled).toBeTrue();
    (el('[data-testid="timeline-recent"]') as HTMLButtonElement).click();
    expect(dispatched).toEqual(['/timeline']);
    answer('timeline', true, 'Session timeline\n... /timeline next', { menu: 'timeline', older: true });
    expect(el('[data-testid="task-reports-text"]')!.textContent).toContain('Session timeline');
    expect(older.disabled).toBeFalse();
    older.click();
    expect(dispatched).toEqual(['/timeline', '/timeline next']);
    // The footer text is never parsed: only data.older enables the button.
    answer('timeline', true, 'oldest page /timeline next', { menu: 'timeline', older: false });
    expect(older.disabled).toBeTrue();
  });

  it('follows the timeline as a stream that stays available during a run and stops on toggle or destroy', () => {
    const follow = el('[data-testid="timeline-follow"]') as HTMLButtonElement;
    expect(follow.disabled).toBeTrue(); // No session to follow yet.
    let opened = 0;
    let closed = 0;
    let stream = new Subject<TimelineFollowUpdate>();
    // Each Follow opens its own stream; closing one counts, as the service closes its EventSource.
    component.followTimeline = () => {
      opened++;
      const current = stream = new Subject<TimelineFollowUpdate>();
      return new Observable<TimelineFollowUpdate>(subscriber => {
        const sub = current.subscribe(subscriber);
        return () => { closed++; sub.unsubscribe(); };
      });
    };
    component.disabled = true; // A run is working: the other buttons wait, Follow does not.
    fixture.detectChanges();
    expect(follow.disabled).toBeFalse();
    follow.click();
    fixture.detectChanges();
    expect(opened).toBe(1);
    expect(follow.textContent).toContain('Stop following');
    stream.next({ type: 'timeline', text: 'Session timeline\nrun.started', at: '2026-11-25T00:00:00Z' });
    fixture.detectChanges();
    expect(el('[data-testid="task-reports-text"]')!.textContent).toContain('run.started');
    expect(el('[data-testid="timeline-follow-status"]')!.textContent).toContain('updated');
    stream.next({ type: 'timeline', text: 'Session timeline\ntool.started' });
    fixture.detectChanges();
    expect(el('[data-testid="task-reports-text"]')!.textContent).toContain('tool.started');
    expect(dispatched).toEqual([], 'following never posts a chat message');

    follow.click(); // Stop.
    fixture.detectChanges();
    expect(closed).toBe(1);
    expect(follow.textContent).toContain('Follow');
    expect(el('[data-testid="timeline-follow-status"]')!.textContent).toContain('Follow stopped.');

    follow.click(); // Follow again; the server ends this one, and the panel lets the stream go.
    stream.next({ type: 'timeline_end', reason: 'Follow ended after 30 minutes; follow again to continue.' });
    fixture.detectChanges();
    expect(component.following).toBeFalse();
    expect(closed).toBe(2);
    expect(el('[data-testid="timeline-follow-status"]')!.textContent).toContain('follow again');

    follow.click(); // A dropped stream surfaces as an error; destroying the panel closes a live one.
    stream.error(new Error('Timeline follow disconnected'));
    fixture.detectChanges();
    expect(el('[data-testid="task-reports-error"]')!.textContent).toContain('disconnected');
    follow.click();
    const before = closed;
    fixture.destroy();
    expect(closed).toBe(before + 1);
    expect(opened).toBe(4);
  });

  it('accepts only well-formed task rows and never parses text', () => {
    expect(sessionTasks({ menu: 'todos', items: [{ id: '1', subject: 'ok', status: 'pending' },
      { id: '../x', subject: 'bad id', status: 'pending' }, { id: '2', subject: 'bad', status: 'weird' },
      { id: 3, subject: 'numeric', status: 'pending' }] })!.map(task => task.id)).toEqual(['1']);
    expect(sessionTasks({ menu: 'other', items: [] })).toBeNull();
    expect(sessionTasks('Tasks [1/1]')).toBeNull();
    expect(timelineHasOlder({ menu: 'timeline', older: true })).toBeTrue();
    expect(timelineHasOlder({ menu: 'timeline', older: 'yes' })).toBeFalse();
    expect(timelineHasOlder({ menu: 'todos', older: true })).toBeFalse();
    expect(timelineHasOlder('older')).toBeFalse();
  });
});
