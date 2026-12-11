import { useEffect, useState, type ChangeEvent } from 'react';
import type { UpdateWebsiteRequest, WebsiteDetail } from '../../api/types';
import { fmtInt } from '../../lib/format';
import { Button, ErrorBanner, TextField } from '../ui';

/**
 * "Rate limiting" card: token-bucket limits the gateway enforces before forwarding (HTTP 429 with Retry-After and
 * X-RateLimit-* headers). Self-contained: owns its form state and talks to the page only through `onUpdate`
 * (PUT /api/websites/{id}). A blank field or 0 turns that limit off.
 */

const MAX_RATE = 1_000_000;
const MAX_BURST = 10_000_000;

type Field = 'requestsPerSecond' | 'burstCapacity' | 'perClientRequestsPerSecond' | 'perClientBurstCapacity';
type Values = Record<Field, string>;
type Errors = Partial<Record<Field, string>>;

const FIELDS: Field[] = ['requestsPerSecond', 'burstCapacity', 'perClientRequestsPerSecond', 'perClientBurstCapacity'];

function fromWebsite(w: WebsiteDetail): Values {
  const v = (n: number | null | undefined) => (n == null || n <= 0 ? '' : String(n));
  return {
    requestsPerSecond: v(w.requestsPerSecond),
    burstCapacity: v(w.burstCapacity),
    perClientRequestsPerSecond: v(w.perClientRequestsPerSecond),
    perClientBurstCapacity: v(w.perClientBurstCapacity),
  };
}

/** '' and '0' mean "off" (0); otherwise a whole number in [1, max], or NaN if invalid. */
function parse(raw: string, max: number): number {
  const s = raw.trim();
  if (s === '') return 0;
  if (!/^\d+$/.test(s)) return NaN;
  const n = Number(s);
  return n <= max ? n : NaN;
}

/** Validates the form. Exported for tests. */
export function validateRateLimits(values: Values): { errors: Errors; request: UpdateWebsiteRequest | null } {
  const errors: Errors = {};
  const n = {
    requestsPerSecond: parse(values.requestsPerSecond, MAX_RATE),
    burstCapacity: parse(values.burstCapacity, MAX_BURST),
    perClientRequestsPerSecond: parse(values.perClientRequestsPerSecond, MAX_RATE),
    perClientBurstCapacity: parse(values.perClientBurstCapacity, MAX_BURST),
  };
  for (const f of FIELDS) {
    if (Number.isNaN(n[f])) {
      const max = f.toLowerCase().includes('burst') ? MAX_BURST : MAX_RATE;
      errors[f] = `Whole number from 0 to ${fmtInt(max)}`;
    }
  }
  if (!errors.burstCapacity && !errors.requestsPerSecond && n.requestsPerSecond > 0 && n.burstCapacity > 0 && n.burstCapacity < n.requestsPerSecond) {
    errors.burstCapacity = `Must be at least the rate (${fmtInt(n.requestsPerSecond)})`;
  }
  if (
    !errors.perClientBurstCapacity &&
    !errors.perClientRequestsPerSecond &&
    n.perClientRequestsPerSecond > 0 &&
    n.perClientBurstCapacity > 0 &&
    n.perClientBurstCapacity < n.perClientRequestsPerSecond
  ) {
    errors.perClientBurstCapacity = `Must be at least the rate (${fmtInt(n.perClientRequestsPerSecond)})`;
  }
  // Always send all four: 0 clears a limit on the gateway, so the saved state is exactly what the form shows.
  return { errors, request: Object.keys(errors).length ? null : n };
}

function describe(rate: number | null | undefined, burst: number | null | undefined): string {
  if (!rate) return 'off';
  return `${fmtInt(rate)} req/s, burst ${fmtInt(burst && burst > rate ? burst : rate)}`;
}

export function RateLimitPanel({ website, onUpdate }: { website: WebsiteDetail; onUpdate: (req: UpdateWebsiteRequest) => Promise<void> }) {
  const [values, setValues] = useState<Values>(() => fromWebsite(website));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const saved = fromWebsite(website);
  const savedKey = FIELDS.map((f) => saved[f]).join('|');
  useEffect(() => {
    // Reset only when the stored limits change (e.g. after a save), not on every poll of the website.
    setValues(fromWebsite(website));
  }, [savedKey]); // website is read through savedKey

  const { errors, request } = validateRateLimits(values);
  const dirty = FIELDS.some((f) => normalize(values[f]) !== saved[f]);
  const set = (f: Field) => (e: ChangeEvent<HTMLInputElement>) => setValues((v) => ({ ...v, [f]: e.target.value }));

  async function save() {
    if (!request) return;
    setBusy(true);
    setError(null);
    try {
      await onUpdate(request);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  const burstWithoutRate = (rate: string, burst: string) => parse(rate, MAX_RATE) === 0 && parse(burst, MAX_BURST) > 0;

  return (
    <form
      className="space-y-4"
      aria-label="Rate limiting settings"
      onSubmit={(e) => {
        e.preventDefault();
        void save();
      }}
    >
      <p className="text-sm text-slate-600">
        Requests over a limit are refused by the gateway with <span className="font-medium">HTTP 429</span> and a{' '}
        <code className="text-xs">Retry-After</code> header, before they reach any server. Each limit is a token bucket: the rate is the sustained
        requests per second, the burst is how many can arrive at once. <span className="font-medium">Leave a field blank or enter 0 to turn that limit off.</span>
      </p>

      <div className="grid gap-6 md:grid-cols-2">
        <fieldset className="space-y-3">
          <legend className="text-sm font-semibold text-slate-800">Whole website</legend>
          <p className="text-xs text-slate-500">
            Shared by all visitors. Now: <span className="font-medium text-slate-700">{describe(website.requestsPerSecond, website.burstCapacity)}</span>
          </p>
          <div className="grid grid-cols-2 gap-3">
            <TextField
              label="Requests / second"
              type="number"
              inputMode="numeric"
              min={0}
              max={MAX_RATE}
              placeholder="off"
              value={values.requestsPerSecond}
              onChange={set('requestsPerSecond')}
              error={errors.requestsPerSecond}
            />
            <TextField
              label="Burst capacity"
              type="number"
              inputMode="numeric"
              min={0}
              max={MAX_BURST}
              placeholder="= rate"
              value={values.burstCapacity}
              onChange={set('burstCapacity')}
              error={errors.burstCapacity}
              hint={burstWithoutRate(values.requestsPerSecond, values.burstCapacity) ? 'No effect until a rate is set' : 'Blank = same as the rate'}
            />
          </div>
        </fieldset>

        <fieldset className="space-y-3">
          <legend className="text-sm font-semibold text-slate-800">Per client IP</legend>
          <p className="text-xs text-slate-500">
            Each visitor separately (IPv6: per /64). Now:{' '}
            <span className="font-medium text-slate-700">{describe(website.perClientRequestsPerSecond, website.perClientBurstCapacity)}</span>
          </p>
          <div className="grid grid-cols-2 gap-3">
            <TextField
              label="Requests / second per client"
              type="number"
              inputMode="numeric"
              min={0}
              max={MAX_RATE}
              placeholder="off"
              value={values.perClientRequestsPerSecond}
              onChange={set('perClientRequestsPerSecond')}
              error={errors.perClientRequestsPerSecond}
            />
            <TextField
              label="Burst capacity per client"
              type="number"
              inputMode="numeric"
              min={0}
              max={MAX_BURST}
              placeholder="= rate"
              value={values.perClientBurstCapacity}
              onChange={set('perClientBurstCapacity')}
              error={errors.perClientBurstCapacity}
              hint={
                burstWithoutRate(values.perClientRequestsPerSecond, values.perClientBurstCapacity) ? 'No effect until a rate is set' : 'Blank = same as the rate'
              }
            />
          </div>
        </fieldset>
      </div>

      <div className="flex items-center gap-3">
        <Button type="submit" variant="secondary" disabled={!dirty || !request} busy={busy}>
          Save rate limits
        </Button>
        {dirty && !busy && (
          <button type="button" className="text-sm text-slate-500 hover:text-slate-700" onClick={() => setValues(saved)}>
            Discard changes
          </button>
        )}
      </div>
      {error && <ErrorBanner message={error} onDismiss={() => setError(null)} />}
    </form>
  );
}

/** "0" and "" both mean off, so typing 0 into an empty field is not a change. */
function normalize(raw: string): string {
  const s = raw.trim();
  return /^0+$/.test(s) ? '' : s;
}
