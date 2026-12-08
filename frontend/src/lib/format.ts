import type { ServerStatus } from '../api/types';

export const fmtPercent = (v: number | null | undefined, digits = 1) =>
  v == null ? '—' : `${v.toFixed(digits)}%`;

export const fmtMs = (v: number | null | undefined) =>
  v == null ? '—' : v >= 1000 ? `${(v / 1000).toFixed(2)} s` : `${Math.round(v)} ms`;

/** errorRate is a fraction 0-1 on the wire; shown as a percentage. */
export const fmtErrorRate = (v: number | null | undefined) => (v == null ? '—' : `${(v * 100).toFixed(2)}%`);

export const fmtInt = (v: number | null | undefined) => (v == null ? '—' : v.toLocaleString());

export const fmtTime = (iso: string | null | undefined) =>
  iso ? new Date(iso).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' }) : '—';

export const fmtDateTime = (iso: string | null | undefined) => (iso ? new Date(iso).toLocaleString() : '—');

export const isRoutable = (s: ServerStatus) => s === 'HEALTHY' || s === 'DEGRADED';

export const strategyLabel = (s: string) => (s === 'AI_WEIGHTED' ? 'AI weighted' : 'Round robin');
