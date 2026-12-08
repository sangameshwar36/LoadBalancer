import { useState, type FormEvent } from 'react';
import { ApiError } from '../../api/client';
import type { CreateServerRequest } from '../../api/types';
import { Button, ErrorBanner, TextField } from '../ui';

export function AddServerForm({ onAdd, suggestedName }: { onAdd: (req: CreateServerRequest) => Promise<void>; suggestedName: string }) {
  const [serverName, setServerName] = useState('');
  const [baseUrl, setBaseUrl] = useState('');
  const [healthEndpoint, setHealthEndpoint] = useState('/health');
  const [metricsEndpoint, setMetricsEndpoint] = useState('/metrics');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});

  async function submit(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    setFieldErrors({});
    try {
      await onAdd({
        serverName: (serverName || suggestedName).trim(),
        baseUrl: baseUrl.trim(),
        healthEndpoint: healthEndpoint.trim() || undefined,
        metricsEndpoint: metricsEndpoint.trim() || undefined,
      });
      setServerName('');
      setBaseUrl('');
    } catch (err) {
      if (err instanceof ApiError) setFieldErrors(err.fieldErrors);
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <form onSubmit={submit} className="space-y-4" noValidate>
      {error && <ErrorBanner message={error} onDismiss={() => setError(null)} />}
      <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
        <TextField label="Server name" value={serverName} onChange={(e) => setServerName(e.target.value)} placeholder={suggestedName} maxLength={100} error={fieldErrors.serverName} />
        <TextField label="Base URL" required value={baseUrl} onChange={(e) => setBaseUrl(e.target.value)} placeholder="http://127.0.0.1:9001" error={fieldErrors.baseUrl} />
        <TextField label="Health endpoint" value={healthEndpoint} onChange={(e) => setHealthEndpoint(e.target.value)} placeholder="/health" error={fieldErrors.healthEndpoint} />
        <TextField label="Metrics endpoint" value={metricsEndpoint} onChange={(e) => setMetricsEndpoint(e.target.value)} placeholder="/metrics" error={fieldErrors.metricsEndpoint} />
      </div>
      <div className="flex justify-end">
        <Button type="submit" busy={busy} disabled={!baseUrl.trim()}>
          + Add server
        </Button>
      </div>
    </form>
  );
}
