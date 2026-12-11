import type { ScaleAction, TrafficEventPhase } from '../api/types';

const REASONS: Record<string, string> = {
  PREDICTIVE_SCHEDULED_EVENT: 'Scheduled event pre-warm',
  PREDICTIVE_SURGE: 'Predicted surge',
  SATURATION_KNEE_SCALE_UP: 'Latency knee',
  DEGRADED_SERVER_SCALE_UP: 'Degraded server',
  SERVER_STRESS_SCALE_UP: 'Server under stress',
  EXCESS_CAPACITY_SCALE_DOWN: 'Excess capacity',
  POLICY_MIN_ACTIVE_SERVERS: 'Below minimum servers',
  POLICY_MAX_ACTIVE_SERVERS: 'Above maximum servers',
  MANUAL_PAUSE: 'Manual pause',
  MANUAL_WAKE: 'Manual wake',
  STABLE: 'Stable',
  AT_MAX_CAPACITY: 'At maximum capacity',
  INSUFFICIENT_DATA: 'Collecting data',
  ML_ENGINE_UNAVAILABLE: 'ml-engine unreachable',
};

/** Human label for an autoscaling reason code; unknown codes are title-cased. */
export function reasonLabel(code: string | null | undefined): string {
  if (!code) return '—';
  return REASONS[code] ?? code.toLowerCase().replace(/_/g, ' ').replace(/^\w/, (c) => c.toUpperCase());
}

/** Fraction 0-1 as a whole percentage. */
export function satPct(v: number | null | undefined): string {
  return v == null ? '—' : `${Math.round(v * 100)}%`;
}

export function fmtRps(v: number | null | undefined): string {
  return v == null ? '—' : v < 10 ? v.toFixed(1) : Math.round(v).toString();
}

export const ACTION_STYLES: Record<ScaleAction, { label: string; icon: string; badge: string }> = {
  SCALE_UP: { label: 'Scale up', icon: '▲', badge: 'bg-blue-50 text-blue-800 ring-blue-600/30' },
  SCALE_DOWN: { label: 'Scale down', icon: '▼', badge: 'bg-violet-50 text-violet-800 ring-violet-600/30' },
  HOLD: { label: 'Hold', icon: '■', badge: 'bg-slate-100 text-slate-700 ring-slate-500/30' },
};

export const PHASE_STYLES: Record<TrafficEventPhase, { label: string; badge: string }> = {
  SCHEDULED: { label: 'Scheduled', badge: 'bg-slate-100 text-slate-700 ring-slate-500/30' },
  PRE_WARMING: { label: 'Pre-warming', badge: 'bg-amber-50 text-amber-800 ring-amber-600/40' },
  ACTIVE: { label: 'Live now', badge: 'bg-green-100 text-green-800 ring-green-600/30' },
  ENDED: { label: 'Ended', badge: 'bg-slate-50 text-slate-500 ring-slate-400/30' },
};

/** Value for an <input type="datetime-local"> in the browser's time zone. */
export function toLocalInput(d: Date): string {
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

/** Outcome of the latest evaluation, in words. */
export function outcomeLabel(outcome: string | null | undefined): string | null {
  switch (outcome) {
    case 'APPLIED':
      return 'applied';
    case 'COOLDOWN':
      return 'waiting for the cooldown';
    case 'SETTLING':
      return 'waiting for the last scale-up to settle';
    case 'REJECTED':
      return 'skipped: the target changed';
    case 'FAILED':
      return 'failed';
    default:
      return null;
  }
}
