import { Component, Input } from '@angular/core';

export interface ElthoriaDashboardSnapshot {
  schemaVersion?: string;
  title?: string;
  status?: string;
  lines?: string[];
  game?: {
    status?: string;
    id?: number;
    name?: string;
    system?: string;
  };
  character?: {
    status?: string;
    id?: number;
    name?: string;
    level?: number;
    ancestry?: string;
    currentHp?: number;
    maxHp?: number;
  };
  world?: {
    status?: string;
    id?: number;
    name?: string;
    week?: number;
    season?: string;
    latestVisibleEvent?: string;
  };
  scene?: {
    status?: string;
    title?: string;
    location?: string;
    week?: number;
  };
  combat?: {
    status?: string;
    name?: string;
    round?: number;
    turn?: number;
    combatants?: number;
    currentActor?: string;
  };
  map?: {
    status?: string;
    hex?: string;
    terrain?: string;
    location?: string;
  };
  setup?: {
    required?: boolean;
    guidance?: string;
  };
}

export interface DiceRollRecord {
  die: number;
  raw: number;
  modifier: number;
  total: number;
  isCritSuccess: boolean;
  isCritFail: boolean;
  label: string;
  timestamp: number;
}

@Component({
  selector: 'app-elthoria-vtt-hud',
  standalone: false,
  template: `
    <section class="vtt-hud-ribbon" [class.vtt-light]="!darkTheme" aria-label="Tabletop HUD">
      <div class="hud-trackers">
        <!-- Campaign & Ruleset -->
        <div class="hud-chip campaign-chip" [title]="campaignTooltip">
          <span class="chip-crest" aria-hidden="true">
            <mat-icon>shield</mat-icon>
          </span>
          <div class="chip-body">
            <span class="chip-kicker">{{ gameSystem }}</span>
            <span class="chip-value">{{ campaignName }}</span>
          </div>
          <span class="chip-tag" [class.tag-setup]="isSetup">{{ statusTag }}</span>
        </div>

        <!-- Hero Vitality -->
        <div class="hud-chip hero-chip" [class.chip-active]="heroActive" [title]="heroTooltip">
          <span class="chip-icon" aria-hidden="true">
            <mat-icon>favorite</mat-icon>
          </span>
          <div class="chip-body">
            <span class="chip-kicker">
              {{ heroActive ? heroSubtitle : 'Party Hero' }}
            </span>
            <div class="hero-vital-row" *ngIf="heroActive; else noHero">
              <span class="chip-value">{{ dashboard?.character?.name }}</span>
              <span class="hp-meter" [title]="'HP ' + heroCurrentHp + ' / ' + heroMaxHp">
                <span class="hp-fill" [style.width.%]="heroHpPercent" [ngClass]="heroHpClass"></span>
              </span>
              <span class="hp-text">{{ heroCurrentHp }}/{{ heroMaxHp }}</span>
            </div>
            <ng-template #noHero>
              <span class="chip-value muted">Awaiting Hero</span>
            </ng-template>
          </div>
        </div>

        <!-- World & Scene -->
        <div class="hud-chip world-chip" [class.chip-active]="worldActive || sceneActive" [title]="worldTooltip">
          <span class="chip-icon" aria-hidden="true">
            <mat-icon>explore</mat-icon>
          </span>
          <div class="chip-body">
            <span class="chip-kicker">{{ worldKicker }}</span>
            <span class="chip-value" [class.muted]="!worldActive && !sceneActive && !mapLocation">
              {{ sceneSummary }}
            </span>
          </div>
          <span class="hex-coord-tag" *ngIf="dashboard?.map?.hex">
            Hex {{ dashboard?.map?.hex }}
          </span>
        </div>

        <!-- Combat / Initiative -->
        <div class="hud-chip combat-chip" [class.combat-live]="combatActive" [title]="combatTooltip">
          <span class="chip-icon" aria-hidden="true">
            <mat-icon>{{ combatActive ? 'local_fire_department' : 'nights_stay' }}</mat-icon>
          </span>
          <div class="chip-body">
            <span class="chip-kicker">{{ combatActive ? 'Initiative Active' : 'Table Pace' }}</span>
            <span class="chip-value" *ngIf="combatActive; else explorationPace">
              Rd {{ dashboard?.combat?.round || 1 }} · Turn {{ dashboard?.combat?.turn || 1 }}
              <span class="actor-highlight" *ngIf="dashboard?.combat?.currentActor">
                — {{ dashboard?.combat?.currentActor }}
              </span>
            </span>
            <ng-template #explorationPace>
              <span class="chip-value calm">Exploration</span>
            </ng-template>
          </div>
        </div>
      </div>

      <!-- Interactive Polyhedral Dice Tray -->
      <div class="dice-tray" aria-label="Polyhedral Dice Tray">
        <span class="tray-label">
          <mat-icon>casino</mat-icon>
          <span>Dice</span>
        </span>
        <div class="dice-buttons">
          <button type="button" class="die-btn" *ngFor="let die of diceSides"
                  [class.die-d20]="die === 20"
                  [title]="'Roll 1d' + die + (modifier !== 0 ? (modifier > 0 ? ' + ' + modifier : ' - ' + (-modifier)) : '')"
                  (click)="rollDie(die)">
            <span class="die-face">d{{ die }}</span>
          </button>
        </div>

        <div class="mod-stepper" title="Roll modifier">
          <button type="button" class="mod-btn" (click)="adjustModifier(-1)" aria-label="Decrease dice modifier">−</button>
          <span class="mod-value">{{ modifier >= 0 ? '+' + modifier : modifier }}</span>
          <button type="button" class="mod-btn" (click)="adjustModifier(1)" aria-label="Increase dice modifier">+</button>
        </div>

        <div class="roll-readout" *ngIf="lastRoll as roll"
             [class.crit-success]="roll.isCritSuccess"
             [class.crit-fail]="roll.isCritFail"
             [class.roll-flash]="rollPulse"
             [title]="rollHistoryTooltip">
          <span class="roll-expr">{{ roll.label }}</span>
          <strong class="roll-total">{{ roll.total }}</strong>
          <span class="crit-tag" *ngIf="roll.isCritSuccess">NAT 20</span>
          <span class="crit-tag fail" *ngIf="roll.isCritFail">NAT 1</span>
          <button type="button" class="copy-roll-btn" (click)="copyLastRoll()"
                  [title]="copiedRoll ? 'Copied!' : 'Copy roll result for GM chat'"
                  aria-label="Copy dice roll">
            <mat-icon>{{ copiedRoll ? 'check' : 'content_copy' }}</mat-icon>
          </button>
        </div>
      </div>
    </section>
  `,
  styles: [`
    :host {
      display: block;
      flex: 0 0 auto;
    }

    .vtt-hud-ribbon {
      --hud-bg: linear-gradient(180deg, rgba(20, 25, 36, 0.98) 0%, rgba(15, 19, 28, 0.98) 100%);
      --hud-border: rgba(201, 162, 75, 0.28);
      --hud-chip-bg: rgba(255, 255, 255, 0.035);
      --hud-chip-border: rgba(201, 162, 75, 0.18);
      --hud-gold: #e0b861;
      --hud-gold-soft: rgba(224, 184, 97, 0.16);
      --hud-text: #eef0f6;
      --hud-muted: #98a2b8;
      --hud-kicker: #b8a374;
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      flex-wrap: wrap;
      padding: 6px 14px;
      background: var(--hud-bg);
      border-bottom: 1px solid var(--hud-border);
      box-shadow: inset 0 1px 0 rgba(255, 232, 178, 0.06);
      color: var(--hud-text);
    }

    .vtt-hud-ribbon.vtt-light {
      --hud-bg: linear-gradient(180deg, #f4ede0 0%, #ece3d2 100%);
      --hud-border: rgba(148, 107, 36, 0.3);
      --hud-chip-bg: rgba(255, 252, 245, 0.85);
      --hud-chip-border: rgba(148, 107, 36, 0.24);
      --hud-gold: #8c6218;
      --hud-gold-soft: rgba(140, 98, 24, 0.12);
      --hud-text: #221c14;
      --hud-muted: #6c6050;
      --hud-kicker: #7d5b20;
      box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.7);
    }

    .hud-trackers {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
      min-width: 0;
    }

    .hud-chip {
      display: inline-flex;
      align-items: center;
      gap: 8px;
      padding: 4px 10px;
      border-radius: 8px;
      background: var(--hud-chip-bg);
      border: 1px solid var(--hud-chip-border);
      min-height: 34px;
      max-width: 280px;
    }

    .chip-crest,
    .chip-icon {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      width: 24px;
      height: 24px;
      border-radius: 6px;
      background: var(--hud-gold-soft);
      color: var(--hud-gold);
      flex-shrink: 0;
    }

    .chip-crest mat-icon,
    .chip-icon mat-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
    }

    .hero-chip.chip-active .chip-icon {
      background: rgba(46, 184, 114, 0.16);
      color: #4ade80;
    }

    .combat-chip.combat-live {
      background: rgba(217, 72, 72, 0.16);
      border-color: rgba(239, 68, 68, 0.55);
      box-shadow: 0 0 12px rgba(217, 72, 72, 0.2);
    }

    .combat-chip.combat-live .chip-icon {
      background: rgba(239, 68, 68, 0.25);
      color: #ff6b6b;
      animation: combatPulse 1.8s ease-in-out infinite;
    }

    @keyframes combatPulse {
      0%, 100% { transform: scale(1); opacity: 1; }
      50% { transform: scale(1.08); opacity: 0.78; }
    }

    .chip-body {
      display: flex;
      flex-direction: column;
      min-width: 0;
      line-height: 1.15;
    }

    .chip-kicker {
      font-size: 0.64rem;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.07em;
      color: var(--hud-kicker);
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }

    .chip-value {
      font-size: 0.79rem;
      font-weight: 600;
      color: var(--hud-text);
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }

    .chip-value.muted {
      color: var(--hud-muted);
      font-weight: 500;
    }

    .chip-value.calm {
      color: #7dd3a8;
    }

    .vtt-light .chip-value.calm {
      color: #1f7a4c;
    }

    .actor-highlight {
      color: #fca5a5;
    }

    .vtt-light .actor-highlight {
      color: #b91c1c;
    }

    .chip-tag {
      font-size: 0.64rem;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.06em;
      padding: 2px 6px;
      border-radius: 999px;
      background: rgba(46, 184, 114, 0.16);
      color: #4ade80;
      border: 1px solid rgba(46, 184, 114, 0.35);
      flex-shrink: 0;
    }

    .vtt-light .chip-tag {
      color: #166534;
    }

    .chip-tag.tag-setup {
      background: var(--hud-gold-soft);
      color: var(--hud-gold);
      border-color: var(--hud-border);
    }

    .hex-coord-tag {
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      font-size: 0.68rem;
      font-weight: 600;
      padding: 2px 6px;
      border-radius: 5px;
      background: var(--hud-gold-soft);
      color: var(--hud-gold);
      flex-shrink: 0;
    }

    .hero-vital-row {
      display: flex;
      align-items: center;
      gap: 6px;
    }

    .hp-meter {
      width: 54px;
      height: 6px;
      border-radius: 999px;
      background: rgba(255, 255, 255, 0.12);
      overflow: hidden;
      flex-shrink: 0;
    }

    .vtt-light .hp-meter {
      background: rgba(0, 0, 0, 0.12);
    }

    .hp-fill {
      display: block;
      height: 100%;
      border-radius: 999px;
      transition: width 240ms ease;
    }

    .hp-fill.hp-healthy { background: linear-gradient(90deg, #22c55e, #4ade80); }
    .hp-fill.hp-bloodied { background: linear-gradient(90deg, #d97706, #fbbf24); }
    .hp-fill.hp-critical { background: linear-gradient(90deg, #dc2626, #f87171); }

    .hp-text {
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      font-size: 0.72rem;
      font-weight: 700;
      color: var(--hud-text);
    }

    /* Interactive Polyhedral Dice Tray */
    .dice-tray {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
      padding: 3px 8px;
      border-radius: 9px;
      background: var(--hud-chip-bg);
      border: 1px solid var(--hud-chip-border);
    }

    .tray-label {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      font-size: 0.68rem;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.06em;
      color: var(--hud-kicker);
      margin-right: 2px;
    }

    .tray-label mat-icon {
      font-size: 15px;
      width: 15px;
      height: 15px;
      color: var(--hud-gold);
    }

    .dice-buttons {
      display: inline-flex;
      align-items: center;
      gap: 4px;
    }

    .die-btn {
      appearance: none;
      border: 1px solid var(--hud-chip-border);
      background: rgba(255, 255, 255, 0.04);
      color: var(--hud-text);
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      font-size: 0.72rem;
      font-weight: 700;
      padding: 4px 7px;
      border-radius: 6px;
      cursor: pointer;
      transition: transform 110ms ease, border-color 140ms ease, background 140ms ease, color 140ms ease;
    }

    .vtt-light .die-btn {
      background: rgba(255, 255, 255, 0.7);
    }

    .die-btn:hover {
      border-color: var(--hud-gold);
      background: var(--hud-gold-soft);
      color: var(--hud-gold);
      transform: translateY(-1px);
    }

    .die-btn:active {
      transform: scale(0.95);
    }

    .die-btn.die-d20 {
      border-color: rgba(224, 184, 97, 0.45);
      background: var(--hud-gold-soft);
      color: var(--hud-gold);
    }

    .mod-stepper {
      display: inline-flex;
      align-items: center;
      border: 1px solid var(--hud-chip-border);
      border-radius: 6px;
      overflow: hidden;
      margin-left: 2px;
    }

    .mod-btn {
      appearance: none;
      border: none;
      background: transparent;
      color: var(--hud-muted);
      width: 20px;
      height: 24px;
      cursor: pointer;
      font-weight: 700;
      font-size: 0.8rem;
      line-height: 1;
    }

    .mod-btn:hover {
      background: var(--hud-gold-soft);
      color: var(--hud-gold);
    }

    .mod-value {
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      font-size: 0.72rem;
      font-weight: 700;
      min-width: 24px;
      text-align: center;
      color: var(--hud-text);
    }

    .roll-readout {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 3px 8px;
      border-radius: 7px;
      background: rgba(224, 184, 97, 0.14);
      border: 1px solid rgba(224, 184, 97, 0.4);
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      transition: transform 160ms ease, box-shadow 160ms ease;
    }

    .roll-readout.roll-flash {
      transform: scale(1.06);
      box-shadow: 0 0 12px rgba(224, 184, 97, 0.4);
    }

    .roll-readout.crit-success {
      background: rgba(234, 179, 8, 0.24);
      border-color: #facc15;
      box-shadow: 0 0 14px rgba(250, 204, 21, 0.35);
    }

    .roll-readout.crit-fail {
      background: rgba(220, 38, 38, 0.22);
      border-color: #ef4444;
    }

    .roll-expr {
      font-size: 0.7rem;
      color: var(--hud-muted);
    }

    .roll-total {
      font-size: 0.9rem;
      color: var(--hud-gold);
    }

    .roll-readout.crit-fail .roll-total {
      color: #f87171;
    }

    .crit-tag {
      font-size: 0.6rem;
      font-weight: 800;
      letter-spacing: 0.05em;
      padding: 1px 5px;
      border-radius: 4px;
      background: #eab308;
      color: #1a1203;
    }

    .crit-tag.fail {
      background: #ef4444;
      color: #fff;
    }

    .copy-roll-btn {
      appearance: none;
      border: none;
      background: transparent;
      color: var(--hud-muted);
      padding: 2px;
      display: inline-flex;
      align-items: center;
      justify-content: center;
      cursor: pointer;
      border-radius: 4px;
    }

    .copy-roll-btn:hover {
      color: var(--hud-gold);
      background: rgba(255, 255, 255, 0.08);
    }

    .copy-roll-btn mat-icon {
      font-size: 14px;
      width: 14px;
      height: 14px;
    }
  `]
})
export class ElthoriaVttHudComponent {
  @Input() dashboard: ElthoriaDashboardSnapshot | null = null;
  @Input() darkTheme = true;

  readonly diceSides = [4, 6, 8, 10, 12, 20, 100];
  modifier = 0;
  lastRoll: DiceRollRecord | null = null;
  rollHistory: DiceRollRecord[] = [];
  rollPulse = false;
  copiedRoll = false;
  private pulseTimer: any = null;
  private copyTimer: any = null;

  get gameSystem(): string {
    return this.dashboard?.game?.system || 'Pathfinder 1e';
  }

  get campaignName(): string {
    return this.dashboard?.game?.name || 'No Campaign Bound';
  }

  get isSetup(): boolean {
    return this.dashboard?.status === 'SETUP' || this.dashboard?.setup?.required === true;
  }

  get statusTag(): string {
    const s = (this.dashboard?.status || '').toUpperCase();
    if (s === 'READY') return 'Active';
    if (s === 'SETUP') return 'Setup';
    if (s === 'PARTIAL') return 'Partial';
    return 'Table';
  }

  get campaignTooltip(): string {
    return this.dashboard?.setup?.guidance
      || (this.dashboard?.lines?.join('\n') || 'Live confirmed campaign state from Elthoria');
  }

  get heroActive(): boolean {
    return this.dashboard?.character?.status === 'ACTIVE' && !!this.dashboard?.character?.name;
  }

  get heroSubtitle(): string {
    const c = this.dashboard?.character;
    if (!c) return 'Party Hero';
    const parts: string[] = [];
    if (c.level !== undefined) parts.push(`Lv ${c.level}`);
    if (c.ancestry) parts.push(c.ancestry);
    return parts.join(' · ') || 'Party Hero';
  }

  get heroCurrentHp(): number {
    return this.dashboard?.character?.currentHp ?? 0;
  }

  get heroMaxHp(): number {
    return this.dashboard?.character?.maxHp ?? 0;
  }

  get heroHpPercent(): number {
    if (!this.heroMaxHp) return 0;
    return Math.max(0, Math.min(100, Math.round((this.heroCurrentHp / this.heroMaxHp) * 100)));
  }

  get heroHpClass(): string {
    const pct = this.heroHpPercent;
    if (pct <= 25) return 'hp-critical';
    if (pct <= 50) return 'hp-bloodied';
    return 'hp-healthy';
  }

  get heroTooltip(): string {
    if (!this.heroActive) return 'No active hero bound to session context yet.';
    return `${this.dashboard?.character?.name} (${this.heroSubtitle}) — ${this.heroCurrentHp}/${this.heroMaxHp} HP`;
  }

  get worldActive(): boolean {
    return this.dashboard?.world?.status === 'ACTIVE';
  }

  get sceneActive(): boolean {
    return this.dashboard?.scene?.status === 'ACTIVE';
  }

  get mapLocation(): string {
    return this.dashboard?.map?.location || this.dashboard?.map?.terrain || '';
  }

  get worldKicker(): string {
    const w = this.dashboard?.world;
    if (w?.status === 'ACTIVE') {
      const parts: string[] = [];
      if (w.week !== undefined) parts.push(`Week ${w.week}`);
      if (w.season) parts.push(w.season);
      return parts.join(' · ') || w.name || 'Living World';
    }
    return 'World & Scene';
  }

  get sceneSummary(): string {
    if (this.dashboard?.scene?.status === 'ACTIVE') {
      const title = this.dashboard.scene.title || 'Active Scene';
      const loc = this.dashboard.scene.location;
      return loc ? `${title} — ${loc}` : title;
    }
    if (this.mapLocation) return this.mapLocation;
    if (this.worldActive && this.dashboard?.world?.name) return this.dashboard.world.name;
    return 'Uncharted Frontier';
  }

  get worldTooltip(): string {
    const parts: string[] = [];
    if (this.dashboard?.world?.name) parts.push(`World: ${this.dashboard.world.name}`);
    if (this.dashboard?.world?.latestVisibleEvent) parts.push(`Latest: ${this.dashboard.world.latestVisibleEvent}`);
    if (this.dashboard?.scene?.title) parts.push(`Scene: ${this.dashboard.scene.title}`);
    if (this.dashboard?.map?.hex) parts.push(`Hex: ${this.dashboard.map.hex}`);
    return parts.join('\n') || 'World simulation & current scene telemetry';
  }

  get combatActive(): boolean {
    return this.dashboard?.combat?.status === 'ACTIVE';
  }

  get combatTooltip(): string {
    if (!this.combatActive) return 'No active combat encounter.';
    const c = this.dashboard?.combat;
    return `${c?.name || 'Combat'} — Round ${c?.round || 1}, Turn ${c?.turn || 1} (${c?.combatants || 0} combatants)`;
  }

  get rollHistoryTooltip(): string {
    if (!this.rollHistory.length) return 'Click any polyhedral die to roll';
    return 'Recent rolls:\n' + this.rollHistory
      .slice(0, 6)
      .map(r => `${r.label} → ${r.total}${r.isCritSuccess ? ' (NAT 20!)' : r.isCritFail ? ' (NAT 1!)' : ''}`)
      .join('\n');
  }

  adjustModifier(delta: number): void {
    this.modifier = Math.max(-20, Math.min(30, this.modifier + delta));
  }

  rollDie(sides: number): void {
    const raw = this.secureRandomInt(sides);
    const total = raw + this.modifier;
    const modText = this.modifier === 0
      ? ''
      : this.modifier > 0 ? `+${this.modifier}` : `${this.modifier}`;
    const record: DiceRollRecord = {
      die: sides,
      raw,
      modifier: this.modifier,
      total,
      isCritSuccess: sides === 20 && raw === 20,
      isCritFail: sides === 20 && raw === 1,
      label: `1d${sides}${modText} (${raw}${modText})`,
      timestamp: Date.now()
    };
    this.lastRoll = record;
    this.rollHistory = [record, ...this.rollHistory].slice(0, 8);
    this.copiedRoll = false;
    this.rollPulse = false;
    if (this.pulseTimer) clearTimeout(this.pulseTimer);
    setTimeout(() => {
      this.rollPulse = true;
      this.pulseTimer = setTimeout(() => { this.rollPulse = false; }, 220);
    }, 0);
  }

  copyLastRoll(): void {
    if (!this.lastRoll) return;
    const crit = this.lastRoll.isCritSuccess ? ' [NATURAL 20!]' : this.lastRoll.isCritFail ? ' [NATURAL 1!]' : '';
    const text = `Rolled ${this.lastRoll.label} = ${this.lastRoll.total}${crit}`;
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      navigator.clipboard.writeText(text).catch(() => {});
    }
    this.copiedRoll = true;
    if (this.copyTimer) clearTimeout(this.copyTimer);
    this.copyTimer = setTimeout(() => { this.copiedRoll = false; }, 1600);
  }

  private secureRandomInt(max: number): number {
    if (typeof crypto !== 'undefined' && crypto.getRandomValues) {
      const buf = new Uint32Array(1);
      const limit = Math.floor(0x100000000 / max) * max;
      let val = 0;
      do {
        crypto.getRandomValues(buf);
        val = buf[0];
      } while (val >= limit);
      return (val % max) + 1;
    }
    return Math.floor(Math.random() * max) + 1;
  }
}
