import { Component, EventEmitter, Input, OnChanges, OnDestroy, Output, SimpleChanges } from '@angular/core';
import { CommonModule } from '@angular/common';
import { MatButtonModule } from '@angular/material/button';
import { Observable, Subscription } from 'rxjs';

export interface SessionTask { id: string; subject: string; status: string; priority?: string | null; }
export interface TaskReportsOutcome { command: string; ok: boolean; text: string; data: unknown; }
/** A timeline follow event: a journal page, or the end of the follow and why. */
export interface TimelineFollowUpdate { type: 'timeline' | 'timeline_end'; text?: string; reason?: string; at?: string; }

/** Commands whose outcomes this panel shows; each is answered by the CLI from its own stores. */
export const TASK_REPORT_COMMANDS = ['todos', 'progress-reports', 'progress-reports-subagents', 'dashboard-tasks', 'timeline'];
const TASK_ID = /^[A-Za-z0-9_.-]{1,64}$/;
const STATUSES = ['pending', 'in_progress', 'completed', 'cancelled'];

/** The session's tasks from a /todos outcome (data.menu === 'todos'); text is never parsed. */
export function sessionTasks(value: unknown): SessionTask[] | null {
  if (!value || typeof value !== 'object') return null;
  const data = value as Record<string, unknown>;
  if (data['menu'] !== 'todos' || !Array.isArray(data['items'])) return null;
  return data['items'].filter((row): row is SessionTask => !!row && typeof row === 'object'
      && typeof row.id === 'string' && TASK_ID.test(row.id) && typeof row.subject === 'string'
      && STATUSES.includes(row.status))
    .map(row => ({ id: row.id, subject: row.subject.slice(0, 500), status: row.status,
      priority: typeof row.priority === 'string' ? row.priority : null }));
}

/** Whether a /timeline outcome (data.menu === 'timeline') has an older page for '/timeline next'. */
export function timelineHasOlder(value: unknown): boolean {
  if (!value || typeof value !== 'object') return false;
  const data = value as Record<string, unknown>;
  return data['menu'] === 'timeline' && data['older'] === true;
}

@Component({
  selector: 'app-task-reports', standalone: true,
  imports: [CommonModule, MatButtonModule],
  template: `
    <section aria-label="Tasks and reports" data-testid="task-reports">
      <h3>Tasks and reports</h3>
      <p>This chat's task list, progress reports and activity timeline, as /todos, /progress-reports and /timeline show them in the terminal.</p>
      <div class="tr-actions">
        <button mat-button type="button" data-testid="tasks-refresh" [disabled]="disabled || !!pending" (click)="run('/todos')">Load tasks</button>
        <button mat-button type="button" data-testid="reports-latest" [disabled]="disabled || !!pending" (click)="run('/progress-reports 3')">Progress reports</button>
        <button mat-button type="button" data-testid="reports-subagents" [disabled]="disabled || !!pending" (click)="run('/progress-reports-subagents 3')">Subagent reports</button>
        <button mat-button type="button" data-testid="tasks-dashboard" [disabled]="disabled || !!pending" (click)="run('/dashboard-tasks')">Tasks and subagent runs</button>
        <button mat-button type="button" data-testid="timeline-recent" [disabled]="disabled || !!pending" (click)="run('/timeline')">Timeline</button>
        <button mat-button type="button" data-testid="timeline-older" [disabled]="disabled || !!pending || !olderPage" (click)="run('/timeline next')">Older</button>
        <!-- Follow is a read-only stream, so it stays available while a run is working. -->
        <button mat-button type="button" data-testid="timeline-follow" [disabled]="!followTimeline"
          [attr.aria-pressed]="following" (click)="toggleFollow()">{{ following ? 'Stop following' : 'Follow' }}</button>
      </div>
      <p *ngIf="followStatus" role="status" data-testid="timeline-follow-status">{{ followStatus }}</p>
      <p *ngIf="loaded && !tasks.length" data-testid="tasks-empty">No tasks in this chat.</p>
      <ul *ngIf="tasks.length" data-testid="tasks-list"><li *ngFor="let task of tasks" [attr.data-task-id]="task.id">
        <span class="tr-status">{{ label(task.status) }}</span> #{{ task.id }} {{ task.subject }}
        <button *ngIf="task.status !== 'completed'" mat-button type="button" [disabled]="disabled || !!pending"
          [attr.data-action]="'done'" (click)="edit('done', task)">Done</button>
        <button *ngIf="task.status === 'pending' || task.status === 'in_progress'" mat-button type="button"
          [disabled]="disabled || !!pending" [attr.data-action]="'cancel'" (click)="edit('cancel', task)">Cancel</button>
        <button *ngIf="task.status === 'completed' || task.status === 'cancelled'" mat-button type="button"
          [disabled]="disabled || !!pending" [attr.data-action]="'reopen'" (click)="edit('reopen', task)">Reopen</button>
      </li></ul>
      <p *ngIf="pending" role="status">Loading…</p>
      <p *ngIf="error" role="alert" data-testid="task-reports-error">{{ error }}</p>
      <pre *ngIf="report" role="status" data-testid="task-reports-text">{{ report }}</pre>
    </section>`,
  styles: [`:host { display:block; } section { border-top:1px solid var(--border-color,#ccc); padding:12px 0; }
    pre { white-space:pre-wrap; overflow-wrap:anywhere; max-height:16rem; overflow:auto; }
    ul { padding-left:1rem; } .tr-actions { display:flex; flex-wrap:wrap; gap:4px; } .tr-status { font-weight:600; }`]
})
export class TaskReportsComponent implements OnChanges, OnDestroy {
  @Input() outcome: TaskReportsOutcome | null = null;
  @Input() disabled = false;
  /** Opens a follow of this chat's journal (the terminal's /timeline follow); null when unavailable. */
  @Input() followTimeline: (() => Observable<TimelineFollowUpdate>) | null = null;
  @Output() dispatch = new EventEmitter<string>();
  following = false;
  followStatus = '';
  private followSub: Subscription | null = null;
  tasks: SessionTask[] = [];
  loaded = false;
  pending: string | null = null;
  error = '';
  report = '';
  /** The last timeline page said older evidence exists; the CLI keeps the cursor per chat. */
  olderPage = false;

  ngOnChanges(changes: SimpleChanges): void {
    if (!changes['outcome'] || !this.outcome) return;
    this.pending = null;
    if (!this.outcome.ok) { this.error = this.outcome.text.slice(0, 8000); return; }
    this.error = '';
    const tasks = sessionTasks(this.outcome.data);
    if (tasks) { this.tasks = tasks; this.loaded = true; }
    if (this.outcome.command === 'timeline') this.olderPage = timelineHasOlder(this.outcome.data);
    // The task list renders above; other reports show their text.
    this.report = this.outcome.command === 'todos' ? '' : this.outcome.text.slice(0, 65_536);
  }

  run(command: string): void {
    if (this.disabled || this.pending) return;
    this.pending = command; this.error = '';
    this.dispatch.emit(command);
  }

  edit(action: 'done' | 'cancel' | 'reopen', task: SessionTask): void {
    if (!TASK_ID.test(task.id)) return;
    this.run('/todos ' + action + ' ' + task.id);
  }

  label(status: string): string {
    return status === 'in_progress' ? 'In progress' : status === 'cancelled' ? 'Cancelled'
      : status === 'completed' ? 'Done' : 'Pending';
  }

  /** Start following the journal (each change replaces the page shown), or stop. */
  toggleFollow(): void {
    if (this.following) {
      this.stopFollow();
      this.followStatus = 'Follow stopped.';
      return;
    }
    if (!this.followTimeline) return;
    this.following = true;
    this.error = '';
    this.followStatus = 'Following this chat\'s timeline…';
    this.followSub = this.followTimeline().subscribe({
      next: update => {
        if (update.type === 'timeline' && update.text !== undefined) {
          this.report = update.text.slice(0, 65_536);
          this.followStatus = 'Following · updated ' + new Date(update.at || Date.now()).toLocaleTimeString();
        } else if (update.type === 'timeline_end') {
          // Release the stream here too, not only when it completes, so a new Follow never stacks on it.
          this.stopFollow();
          this.followStatus = update.reason || 'Follow ended.';
        }
      },
      error: (failure: unknown) => {
        this.following = false;
        this.followSub = null;
        this.followStatus = '';
        this.error = failure instanceof Error ? failure.message : 'Timeline follow disconnected';
      },
      complete: () => { this.following = false; this.followSub = null; }
    });
  }

  ngOnDestroy(): void {
    this.stopFollow();
  }

  private stopFollow(): void {
    this.followSub?.unsubscribe();
    this.followSub = null;
    this.following = false;
  }
}
