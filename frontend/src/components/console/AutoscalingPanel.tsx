import { useEffect, useState, type FormEvent } from 'react';
import type {
  AutoscalingStatus,
  CreateTrafficEventRequest,
  ScalingEvent,
  TrafficEvent,
  UpdateWebsiteRequest,
  WebsiteDetail,
} from '../../api/types';
import { ACTION_STYLES, PHASE_STYLES, fmtRps, outcomeLabel, reasonLabel, satPct, toLocalInput } from '../../lib/autoscaling';
import { fmtDateTime, fmtTime } from '../../lib/format';
import { Button, ErrorBanner, StatTile, TextField, Toggle } from '../ui';

interface Props {
  website: WebsiteDetail;
  status: AutoscalingStatus | null;
  events: TrafficEvent[] | null;
  timeline: ScalingEvent[] | null;
  onUpdate: (req: UpdateWebsiteRequest) => Promise<void>;
  onCreateEvent: (req: CreateTrafficEventRequest) => Promise<void>;
  onDeleteEvent: (event: TrafficEvent) => Promise<void>;
}

/**
 * "AI Autoscaling & Seasonal Events" card: policy (on/off, min/max active servers, cooldown), the live saturation
 * forecast, scheduled surge windows and the timeline of scaling decisions.
 */
export function AutoscalingPanel({ website, status, events, timeline, onUpdate, onCreateEvent, onDeleteEvent }: Props) {
  const enabled = website.autoscalingEnabled;
  const d = enabled ? status?.lastDecision ?? null : null;

  return (
    <div className="space-y-6">
      <PolicyForm website={website} onUpdate={onUpdate} />

      {!enabled ? (
        <p className="rounded-md bg-slate-50 px-4 py-3 text-sm text-slate-600 ring-1 ring-slate-200">
          Autoscaling is off, so the pool is static. Turn it on to let the AI drain and pause idle servers, and wake them ahead of
          surges and scheduled events.
        </p>
      ) : (
        <div className="space-y-3">
          <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
            <StatTile label="Current saturation" value={satPct(d?.currentSaturation)} sub={<SaturationMeter value={d?.currentSaturation} knee={d?.kneeSaturation} comfort={d?.comfortSaturation} />} />
            <StatTile
              label="Predicted saturation"
              value={satPct(d?.predictedSaturation)}
              sub={<SaturationMeter value={d?.predictedSaturation} knee={d?.kneeSaturation} comfort={d?.comfortSaturation} />}
            />
            <StatTile label="Forecasted RPS" value={fmtRps(d?.predictedRps)} sub={`now ${fmtRps(d?.currentRps)} req/s · next 60 s`} />
            <StatTile
              label="Active servers"
              value={
                <>
                  {status?.activeServers ?? '—'}
                  <span className="text-base font-normal text-slate-400"> / {website.serverCount}</span>
                </>
              }
              sub={`${status?.pausedServers ?? 0} paused${status?.drainingServers ? ` · ${status.drainingServers} draining` : ''} · range ${website.minActiveServers}–${website.maxActiveServers}`}
            />
          </div>
          <DecisionLine status={status} />
        </div>
      )}

      <div className="grid gap-6 xl:grid-cols-2">
        <section aria-labelledby="events-heading">
          <h3 id="events-heading" className="text-sm font-semibold text-slate-800">
            Seasonal sale &amp; surge windows
          </h3>
          <p className="mt-0.5 text-xs text-slate-500">
            Paused servers are woken before the window starts, so capacity is ready when the traffic arrives.
          </p>
          <EventForm onCreate={onCreateEvent} />
          <EventList events={events} onDelete={onDeleteEvent} />
        </section>
        <section aria-labelledby="timeline-heading">
          <h3 id="timeline-heading" className="text-sm font-semibold text-slate-800">
            Autoscaling decisions timeline
          </h3>
          <p className="mt-0.5 text-xs text-slate-500">Every pause and wake, automatic or manual, newest first.</p>
          <Timeline items={timeline} />
        </section>
      </div>
    </div>
  );
}

function PolicyForm({ website, onUpdate }: { website: WebsiteDetail; onUpdate: (req: UpdateWebsiteRequest) => Promise<void> }) {
  const [min, setMin] = useState(String(website.minActiveServers));
  const [max, setMax] = useState(String(website.maxActiveServers));
  const [cooldown, setCooldown] = useState(String(website.cooldownSeconds));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    setMin(String(website.minActiveServers));
    setMax(String(website.maxActiveServers));
    setCooldown(String(website.cooldownSeconds));
  }, [website.minActiveServers, website.maxActiveServers, website.cooldownSeconds]);

  const dirty =
    min !== String(website.minActiveServers) || max !== String(website.maxActiveServers) || cooldown !== String(website.cooldownSeconds);
  const minN = Number(min);
  const maxN = Number(max);
  const invalid = !Number.isInteger(minN) || !Number.isInteger(maxN) || minN < 1 || maxN < minN || maxN > 256 || !(Number(cooldown) >= 0);

  async function save(req: UpdateWebsiteRequest) {
    setBusy(true);
    setError(null);
    try {
      await onUpdate(req);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-end gap-4">
        <label className="flex items-center gap-2 pb-2 text-sm font-medium text-slate-800">
          <Toggle label="AI autoscaling" checked={website.autoscalingEnabled} disabled={busy} onChange={(v) => save({ autoscalingEnabled: v })} />
          AI autoscaling {website.autoscalingEnabled ? 'on' : 'off'}
        </label>
        <div className="w-28">
          <TextField label="Min active" type="number" min={1} max={256} value={min} onChange={(e) => setMin(e.target.value)} />
        </div>
        <div className="w-28">
          <TextField label="Max active" type="number" min={1} max={256} value={max} onChange={(e) => setMax(e.target.value)} />
        </div>
        <div className="w-32">
          <TextField label="Cooldown (s)" type="number" min={0} max={3600} value={cooldown} onChange={(e) => setCooldown(e.target.value)} />
        </div>
        <Button
          variant="secondary"
          disabled={!dirty || invalid}
          busy={busy}
          onClick={() => save({ minActiveServers: minN, maxActiveServers: maxN, cooldownSeconds: Number(cooldown) })}
        >
          Save limits
        </Button>
      </div>
      {dirty && invalid && <p className="text-xs text-red-600">Use whole numbers with 1 ≤ min ≤ max ≤ 256 and a cooldown of 0 or more.</p>}
      {error && <ErrorBanner message={error} onDismiss={() => setError(null)} />}
    </div>
  );
}

/** Horizontal meter with the comfort (linear latency) and knee markers. */
function SaturationMeter({ value, knee, comfort }: { value: number | null | undefined; knee?: number | null; comfort?: number | null }) {
  if (value == null) return <span>no data yet</span>;
  const v = Math.max(0, Math.min(1, value));
  const zone = knee != null && v >= knee ? 'knee zone' : comfort != null && v <= comfort ? 'linear regime' : 'headroom';
  const color = knee != null && v >= knee ? '#d03b3b' : comfort != null && v <= comfort ? '#338ced' : '#1b64be';
  return (
    <span className="block">
      <span className="relative mt-1 block h-1.5 w-full overflow-hidden rounded-full bg-slate-200" role="meter" aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(v * 100)} aria-label={zone}>
        <span className="absolute inset-y-0 left-0 rounded-full transition-[width] duration-500" style={{ width: `${v * 100}%`, background: color }} />
        {comfort != null && <span className="absolute inset-y-0 w-px bg-slate-500/60" style={{ left: `${comfort * 100}%` }} aria-hidden="true" />}
        {knee != null && <span className="absolute inset-y-0 w-px bg-slate-800/70" style={{ left: `${knee * 100}%` }} aria-hidden="true" />}
      </span>
      <span className="mt-1 block">{zone}</span>
    </span>
  );
}

function DecisionLine({ status }: { status: AutoscalingStatus | null }) {
  const d = status?.lastDecision;
  if (!d) {
    return <p className="text-sm text-slate-500">Waiting for the first evaluation (every poll cycle, about 5 s)…</p>;
  }
  const a = ACTION_STYLES[d.action] ?? ACTION_STYLES.HOLD;
  const outcome = outcomeLabel(d.outcome);
  return (
    <div className="rounded-md bg-slate-50 px-4 py-3 text-sm ring-1 ring-slate-200" role="status" aria-label="Latest autoscaling decision">
      <div className="flex flex-wrap items-center gap-2">
        <span className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-xs font-medium ring-1 ring-inset ${a.badge}`}>
          <span aria-hidden="true">{a.icon}</span> {a.label}
        </span>
        <span className="font-medium text-slate-800">{reasonLabel(d.reason)}</span>
        {d.targetServerNames.length > 0 && <span className="text-slate-600">· {d.targetServerNames.join(', ')}</span>}
        {outcome && <span className="text-slate-500">· {outcome}</span>}
        {d.activeEvent && <span className="text-amber-800">· {d.activeEvent}</span>}
        <span className="ml-auto text-xs text-slate-400">
          {fmtTime(d.evaluatedAt)}
          {d.confidence != null && ` · confidence ${Math.round(d.confidence * 100)}%`}
          {d.source === 'FALLBACK' && ' · fallback policy'}
        </span>
      </div>
      {d.explanation && <p className="mt-1 text-slate-600">{d.explanation}</p>}
      {status && status.cooldownRemainingSeconds > 0 && (
        <p className="mt-1 text-xs text-slate-500">Scale-downs resume in {status.cooldownRemainingSeconds} s (cooldown); scale-ups are never held back.</p>
      )}
    </div>
  );
}

function defaultStart(): Date {
  const d = new Date(Date.now() + 60 * 60 * 1000);
  d.setMinutes(0, 0, 0);
  return d;
}

function EventForm({ onCreate }: { onCreate: (req: CreateTrafficEventRequest) => Promise<void> }) {
  const [name, setName] = useState('Seasonal Sale');
  const [start, setStart] = useState(() => toLocalInput(defaultStart()));
  const [end, setEnd] = useState(() => toLocalInput(new Date(defaultStart().getTime() + 3 * 60 * 60 * 1000)));
  const [preWarm, setPreWarm] = useState('15');
  const [target, setTarget] = useState('4');
  const [multiplier, setMultiplier] = useState('3');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function submit(e: FormEvent) {
    e.preventDefault();
    setError(null);
    const s = new Date(start);
    const en = new Date(end);
    if (!name.trim()) return setError('Give the event a name.');
    if (Number.isNaN(s.getTime()) || Number.isNaN(en.getTime()) || en <= s) return setError('The end time must be after the start time.');
    setBusy(true);
    try {
      await onCreate({
        eventName: name.trim(),
        startTime: s.toISOString(),
        endTime: en.toISOString(),
        preWarmMinutes: Number(preWarm),
        targetMinServers: Number(target),
        expectedTrafficMultiplier: Number(multiplier),
      });
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <form onSubmit={submit} className="mt-3 grid grid-cols-6 gap-3" aria-label="Schedule a surge window">
      <div className="col-span-6">
        <TextField label="Event name" value={name} maxLength={200} onChange={(e) => setName(e.target.value)} />
      </div>
      <div className="col-span-6 sm:col-span-3">
        <TextField label="Starts" type="datetime-local" value={start} onChange={(e) => setStart(e.target.value)} />
      </div>
      <div className="col-span-6 sm:col-span-3">
        <TextField label="Ends" type="datetime-local" value={end} onChange={(e) => setEnd(e.target.value)} />
      </div>
      <div className="col-span-3 sm:col-span-2">
        <TextField label="Pre-warm (min)" type="number" min={0} max={10080} value={preWarm} onChange={(e) => setPreWarm(e.target.value)} />
      </div>
      <div className="col-span-3 sm:col-span-2">
        <TextField label="Target servers" type="number" min={1} max={256} value={target} onChange={(e) => setTarget(e.target.value)} />
      </div>
      <div className="col-span-3 sm:col-span-2">
        <TextField label="Traffic multiplier" type="number" min={0.1} max={100} step={0.1} value={multiplier} onChange={(e) => setMultiplier(e.target.value)} />
      </div>
      <div className="col-span-6">
        <Button type="submit" busy={busy} className="w-full sm:w-auto">
          Schedule surge window
        </Button>
      </div>
      {error && (
        <div className="col-span-6">
          <ErrorBanner message={error} onDismiss={() => setError(null)} />
        </div>
      )}
    </form>
  );
}

function EventList({ events, onDelete }: { events: TrafficEvent[] | null; onDelete: (e: TrafficEvent) => Promise<void> }) {
  const [deleting, setDeleting] = useState<string | null>(null);
  if (!events) return null;
  if (events.length === 0) {
    return <p className="mt-4 text-sm text-slate-500">No surge windows scheduled.</p>;
  }
  return (
    <ul className="mt-4 divide-y divide-slate-100 rounded-md ring-1 ring-slate-200" aria-label="Scheduled surge windows">
      {events.map((e) => {
        const p = PHASE_STYLES[e.phase] ?? PHASE_STYLES.SCHEDULED;
        return (
          <li key={e.id} className="flex flex-wrap items-center gap-3 px-3 py-2.5 text-sm">
            <div className="min-w-0 flex-1">
              <div className="flex items-center gap-2">
                <span className="font-medium text-slate-900">{e.eventName}</span>
                <span className={`rounded-full px-2 py-0.5 text-xs font-medium ring-1 ring-inset ${p.badge}`}>{p.label}</span>
              </div>
              <div className="text-xs text-slate-500">
                {fmtDateTime(e.startTime)} → {fmtDateTime(e.endTime)} · pre-warm {e.preWarmMinutes} min · ≥ {e.targetMinServers} servers · ×
                {e.expectedTrafficMultiplier} traffic
              </div>
            </div>
            <Button
              variant="ghost"
              className="px-2 py-1 text-xs"
              busy={deleting === e.id}
              aria-label={`Delete ${e.eventName}`}
              onClick={async () => {
                setDeleting(e.id);
                try {
                  await onDelete(e);
                } finally {
                  setDeleting(null);
                }
              }}
            >
              Delete
            </Button>
          </li>
        );
      })}
    </ul>
  );
}

function Timeline({ items }: { items: ScalingEvent[] | null }) {
  if (!items) return null;
  if (items.length === 0) {
    return <p className="mt-4 text-sm text-slate-500">No scaling actions yet.</p>;
  }
  return (
    <ol className="mt-4 max-h-80 space-y-2 overflow-y-auto pr-1" aria-label="Autoscaling decisions">
      {items.map((e) => {
        const a = ACTION_STYLES[e.action];
        return (
          <li key={e.id} className="flex gap-3 rounded-md px-3 py-2 text-sm ring-1 ring-slate-200">
            <span className={`mt-0.5 inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-full text-xs ring-1 ring-inset ${a.badge}`} aria-label={a.label}>
              {a.icon}
            </span>
            <div className="min-w-0 flex-1">
              <div className="flex flex-wrap items-center gap-x-2">
                <span className="font-medium text-slate-900">
                  {e.action === 'SCALE_UP' ? 'Woke' : 'Paused'} {e.serverName ?? 'server'}
                </span>
                <span className="text-slate-600">{reasonLabel(e.reason)}</span>
                {e.trigger === 'MANUAL' && <span className="text-xs text-slate-400">(manual)</span>}
                {e.resultingStatus === 'CIRCUIT_OPEN' && <span className="text-xs text-red-700">failed its health check</span>}
                <span className="ml-auto text-xs text-slate-400">{fmtTime(e.timestamp)}</span>
              </div>
              {e.currentSaturation != null && (
                <div className="text-xs text-slate-500">
                  saturation {satPct(e.currentSaturation)} → {satPct(e.predictedSaturation)} predicted · {fmtRps(e.predictedRps)} req/s forecast
                </div>
              )}
            </div>
          </li>
        );
      })}
    </ol>
  );
}
