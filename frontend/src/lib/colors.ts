import type { ServerStatus } from '../api/types';

/**
 * Categorical series colors, in fixed order (validated palette). A server keeps its slot by its position in the
 * pool sorted by serverName, so filters or refreshes never repaint it. Past 8 servers the colors repeat; the
 * legend and tooltips always name the server.
 */
export const SERIES_COLORS = ['#257de0', '#f47230', '#00b894', '#f2a600', '#ee7fac', '#008a17', '#6a4ce2', '#ec4647'];

export function seriesColor(index: number): string {
  return SERIES_COLORS[index % SERIES_COLORS.length];
}

/** Stable color per server id, from the pool's serverName order. */
export function seriesColorMap(servers: { serverId: string; serverName: string }[]): Map<string, string> {
  const sorted = [...servers].sort((a, b) => a.serverName.localeCompare(b.serverName));
  return new Map(sorted.map((s, i) => [s.serverId, seriesColor(i)]));
}

export interface StatusStyle {
  label: string;
  icon: string;
  /** Tailwind classes for the badge. */
  badge: string;
}

/** Status is never color alone: each badge carries an icon and a label. */
export const STATUS_STYLES: Record<ServerStatus, StatusStyle> = {
  HEALTHY: { label: 'Healthy', icon: '●', badge: 'bg-green-100 text-green-800 ring-green-600/30' },
  DEGRADED: { label: 'Degraded', icon: '▲', badge: 'bg-yellow-100 text-yellow-800 ring-yellow-600/40' },
  CIRCUIT_OPEN: { label: 'Circuit open', icon: '✕', badge: 'bg-red-100 text-red-800 ring-red-600/30' },
  DOWN: { label: 'Down', icon: '✕', badge: 'bg-red-100 text-red-800 ring-red-600/30' },
  DRAINING: { label: 'Draining', icon: '◐', badge: 'bg-amber-50 text-amber-800 ring-amber-600/40' },
  PAUSED: { label: 'Paused', icon: '❚❚', badge: 'bg-slate-100 text-slate-700 ring-slate-500/30' },
};

/** aiScore bar fill: magnitude in one hue, so the bar never competes with the status colors. */
export function scoreBarColor(score: number): string {
  if (score >= 66) return '#1b64be';
  if (score >= 33) return '#338ced';
  return '#84b9f3';
}
