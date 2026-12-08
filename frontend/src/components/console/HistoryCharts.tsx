import { useMemo } from 'react';
import { CartesianGrid, Legend, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';
import type { WebsiteMetricHistory } from '../../api/types';
import { bucketHistory } from '../../lib/history';
import { fmtMs, fmtTime } from '../../lib/format';

const AXIS = { fontSize: 12, fill: '#64748b' };

interface Props {
  history: WebsiteMetricHistory;
  colors: Map<string, string>;
}

/**
 * Two small multiples sharing one time axis: response time and AI score have different units, so each gets its
 * own chart (never a dual y-axis).
 */
export function HistoryCharts({ history, colors }: Props) {
  const rows = useMemo(() => bucketHistory(history), [history]);
  const servers = history.servers;

  if (rows.length === 0) {
    return <p className="py-6 text-center text-sm text-slate-500">No samples yet. Metrics appear after the first poll cycle (every 5 s), or press “Poll &amp; rescore now”.</p>;
  }

  return (
    <div className="grid gap-6 lg:grid-cols-2">
      <MetricChart
        title="Response time"
        rows={rows}
        servers={servers}
        colors={colors}
        suffix="rt"
        tickFormatter={(v) => `${Math.round(v)} ms`}
        valueFormatter={(v) => fmtMs(v)}
      />
      <MetricChart
        title="AI score"
        rows={rows}
        servers={servers}
        colors={colors}
        suffix="score"
        domain={[0, 100]}
        tickFormatter={(v) => `${v}`}
        valueFormatter={(v) => v.toFixed(1)}
      />
    </div>
  );
}

function MetricChart({
  title,
  rows,
  servers,
  colors,
  suffix,
  domain,
  tickFormatter,
  valueFormatter,
}: {
  title: string;
  rows: ReturnType<typeof bucketHistory>;
  servers: WebsiteMetricHistory['servers'];
  colors: Map<string, string>;
  suffix: 'rt' | 'score';
  domain?: [number, number];
  tickFormatter: (v: number) => string;
  valueFormatter: (v: number) => string;
}) {
  return (
    <div>
      <h3 className="mb-2 text-xs font-medium uppercase tracking-wide text-slate-500">{title}</h3>
      <div className="h-64" role="img" aria-label={`${title} over time by server`}>
        <ResponsiveContainer width="100%" height="100%">
          <LineChart data={rows} margin={{ top: 8, right: 16, bottom: 0, left: 0 }}>
            <CartesianGrid vertical={false} stroke="#e2e8f0" />
            <XAxis
              dataKey="t"
              type="number"
              scale="time"
              domain={['dataMin', 'dataMax']}
              tickFormatter={(t) => fmtTime(new Date(t).toISOString())}
              tick={AXIS}
              axisLine={{ stroke: '#cbd5e1' }}
              tickLine={false}
              minTickGap={40}
            />
            <YAxis domain={domain ?? [0, 'auto']} tickFormatter={tickFormatter} tick={AXIS} axisLine={false} tickLine={false} width={56} />
            <Tooltip
              labelFormatter={(t) => fmtTime(new Date(Number(t)).toISOString())}
              formatter={(v, name) => [v == null ? '—' : valueFormatter(Number(v)), name]}
              contentStyle={{ fontSize: 12, borderRadius: 6, borderColor: '#e2e8f0' }}
              itemStyle={{ color: '#334155' }}
              cursor={{ stroke: '#94a3b8', strokeWidth: 1 }}
            />
            {servers.length > 1 && <Legend iconType="plainline" wrapperStyle={{ fontSize: 12, color: '#334155' }} />}
            {servers.map((s) => (
              <Line
                key={s.serverId}
                dataKey={`${s.serverId}:${suffix}`}
                name={s.serverName}
                stroke={colors.get(s.serverId) ?? '#94a3b8'}
                strokeWidth={2}
                dot={false}
                activeDot={{ r: 4, strokeWidth: 2, stroke: '#fff' }}
                connectNulls
                isAnimationActive={false}
              />
            ))}
          </LineChart>
        </ResponsiveContainer>
      </div>
    </div>
  );
}
