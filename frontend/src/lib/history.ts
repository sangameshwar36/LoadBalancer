import type { WebsiteMetricHistory } from '../api/types';

export interface HistoryRow {
  /** Bucket time, epoch ms. */
  t: number;
  /** `${serverId}:rt` -> responseTimeMs, `${serverId}:score` -> aiScore. */
  [key: string]: number | null;
}

/**
 * Merges each server's samples onto one time axis. Samples of one poll cycle land within a second or two of
 * each other, so a sample joins the current bucket while it is within `gapMs` of the bucket's first sample.
 */
export function bucketHistory(history: WebsiteMetricHistory, gapMs = 2500): HistoryRow[] {
  const points = history.servers.flatMap((s) =>
    s.samples
      .filter((x) => x.recordedAt)
      .map((x) => ({ id: s.serverId, t: Date.parse(x.recordedAt as string), rt: x.responseTimeMs, score: x.aiScore ?? null })),
  );
  points.sort((a, b) => a.t - b.t);

  const rows: HistoryRow[] = [];
  let current: HistoryRow | null = null;
  for (const p of points) {
    if (!current || p.t - current.t > gapMs || current[`${p.id}:rt`] !== undefined) {
      current = { t: p.t };
      rows.push(current);
    }
    current[`${p.id}:rt`] = p.rt;
    current[`${p.id}:score`] = p.score;
  }
  return rows;
}
