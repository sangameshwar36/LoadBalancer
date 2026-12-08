import { useState, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { ApiError } from '../api/client';
import { api } from '../api/endpoints';
import type { RoutingStrategy, WebsiteSummary } from '../api/types';
import { usePolling } from '../hooks/usePolling';
import { strategyLabel } from '../lib/format';
import { ActiveBadge, Button, Card, ErrorBanner, Modal, Spinner, TextField } from '../components/ui';
import { useToast } from '../components/Toast';

export function DashboardPage() {
  const sites = usePolling((signal) => api.listWebsites(signal), 15_000, []);
  const [showCreate, setShowCreate] = useState(false);
  const [deleting, setDeleting] = useState<WebsiteSummary | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);

  const list = sites.data ?? [];

  return (
    <div className="space-y-6">
      <div className="flex flex-wrap items-end justify-between gap-4">
        <div>
          <h1 className="text-2xl font-semibold text-slate-900">My websites</h1>
          <p className="mt-1 text-sm text-slate-500">Each website is matched by its Host header and balanced across its server pool.</p>
        </div>
        <Button onClick={() => setShowCreate(true)}>+ Register website</Button>
      </div>

      {sites.error && !(sites.error instanceof ApiError && sites.error.status === 0) && <ErrorBanner message={sites.error.message} />}
      {actionError && <ErrorBanner message={actionError} onDismiss={() => setActionError(null)} />}

      <Card>
        {sites.loading && !sites.data ? (
          <div className="flex items-center gap-2 py-8 text-sm text-slate-500">
            <Spinner /> Loading websites…
          </div>
        ) : sites.error && !sites.data ? (
          <div className="py-10 text-center">
            <p className="text-sm font-medium text-slate-800">Couldn't load your websites</p>
            <p className="mt-1 text-sm text-slate-500">{sites.error.message}</p>
            <Button variant="secondary" className="mt-4" onClick={() => void sites.refresh()}>
              Try again
            </Button>
          </div>
        ) : list.length === 0 ? (
          <div className="py-10 text-center">
            <p className="text-sm text-slate-600">You haven't registered any websites yet.</p>
            <Button className="mt-4" onClick={() => setShowCreate(true)}>
              Register your first website
            </Button>
          </div>
        ) : (
          <div className="-m-5 overflow-x-auto">
            <table className="min-w-full divide-y divide-slate-200 text-sm">
              <thead className="bg-slate-50 text-left text-xs font-medium uppercase tracking-wide text-slate-500">
                <tr>
                  <th className="px-5 py-3">Name</th>
                  <th className="px-5 py-3">Domain host</th>
                  <th className="px-5 py-3">Routing</th>
                  <th className="px-5 py-3">Healthy / servers</th>
                  <th className="px-5 py-3">Status</th>
                  <th className="px-5 py-3 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100">
                {list.map((w) => (
                  <tr key={w.id} className="hover:bg-slate-50">
                    <td className="px-5 py-3 font-medium">
                      <Link to={`/websites/${w.id}`} className="text-blue-700 hover:underline">
                        {w.name}
                      </Link>
                    </td>
                    <td className="px-5 py-3 font-mono text-xs text-slate-700">{w.domainHost}</td>
                    <td className="px-5 py-3 text-slate-700">{strategyLabel(w.routingStrategy)}</td>
                    <td className="px-5 py-3 tabular-nums">
                      <HealthyCount healthy={w.healthyServerCount} total={w.serverCount} />
                    </td>
                    <td className="px-5 py-3">
                      <ActiveBadge active={w.isActive} />
                    </td>
                    <td className="space-x-2 whitespace-nowrap px-5 py-3 text-right">
                      <Link to={`/websites/${w.id}`} className="inline-flex rounded-md px-3 py-2 text-sm font-medium text-slate-600 hover:bg-slate-100 hover:text-slate-900">
                        Open console
                      </Link>
                      <Button variant="danger" onClick={() => setDeleting(w)}>
                        Delete
                      </Button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      <CreateWebsiteModal open={showCreate} onClose={() => setShowCreate(false)} />
      <DeleteWebsiteModal
        site={deleting}
        onClose={() => setDeleting(null)}
        onDeleted={(id) => {
          sites.setData(list.filter((w) => w.id !== id));
          setDeleting(null);
        }}
        onError={setActionError}
      />
    </div>
  );
}

export function HealthyCount({ healthy, total }: { healthy: number; total: number }) {
  if (total === 0) {
    return (
      <span className="inline-flex items-center gap-1 rounded-full bg-amber-50 px-2 py-0.5 text-xs font-medium text-amber-800 ring-1 ring-inset ring-amber-300" title="Requests get 503 until a backend server is added">
        ! No servers yet
      </span>
    );
  }
  const tone = total === 0 ? 'text-slate-500' : healthy === total ? 'text-green-700' : healthy === 0 ? 'text-red-700' : 'text-yellow-700';
  return (
    <span className={`font-medium ${tone}`}>
      {healthy} / {total}
    </span>
  );
}

function CreateWebsiteModal({ open, onClose }: { open: boolean; onClose: () => void }) {
  const navigate = useNavigate();
  const toast = useToast();
  const [name, setName] = useState('');
  const [domainHost, setDomainHost] = useState('');
  const [strategy, setStrategy] = useState<RoutingStrategy>('AI_WEIGHTED');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});

  function close() {
    setName('');
    setDomainHost('');
    setStrategy('AI_WEIGHTED');
    setError(null);
    setFieldErrors({});
    onClose();
  }

  async function submit(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    setFieldErrors({});
    try {
      const created = await api.createWebsite({ name: name.trim(), domainHost: domainHost.trim(), routingStrategy: strategy });
      close();
      toast.show('success', `${created.name} registered`, 'Next: add at least one backend server. Until then, requests for this host get 503.');
      navigate(`/websites/${created.id}`);
    } catch (err) {
      if (err instanceof ApiError) setFieldErrors(err.fieldErrors);
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title="Register a new website" open={open} onClose={close}>
      <form onSubmit={submit} className="space-y-4" noValidate>
        {error && <ErrorBanner message={error} />}
        <TextField label="Name" required maxLength={100} value={name} onChange={(e) => setName(e.target.value)} placeholder="sample_clg" error={fieldErrors.name} />
        <TextField
          label="Domain host"
          required
          value={domainHost}
          onChange={(e) => setDomainHost(e.target.value)}
          placeholder="sample-clg.local"
          error={fieldErrors.domainHost}
          hint="Matched against the Host header of incoming requests. Port and scheme are stripped."
        />
        <fieldset>
          <legend className="text-sm font-medium text-slate-700">Routing strategy</legend>
          <div className="mt-2 grid grid-cols-2 gap-2">
            {(['AI_WEIGHTED', 'ROUND_ROBIN'] as const).map((s) => (
              <label key={s} className={`flex cursor-pointer items-center gap-2 rounded-md px-3 py-2 text-sm ring-1 ${strategy === s ? 'bg-blue-50 ring-blue-500' : 'ring-slate-300'}`}>
                <input type="radio" name="strategy" value={s} checked={strategy === s} onChange={() => setStrategy(s)} className="accent-blue-600" />
                {strategyLabel(s)}
              </label>
            ))}
          </div>
        </fieldset>
        <div className="flex justify-end gap-2 pt-2">
          <Button type="button" variant="secondary" onClick={close}>
            Cancel
          </Button>
          <Button type="submit" busy={busy} disabled={!name.trim() || !domainHost.trim()}>
            Register website
          </Button>
        </div>
      </form>
    </Modal>
  );
}

function DeleteWebsiteModal({
  site,
  onClose,
  onDeleted,
  onError,
}: {
  site: WebsiteSummary | null;
  onClose: () => void;
  onDeleted: (id: string) => void;
  onError: (msg: string) => void;
}) {
  const [busy, setBusy] = useState(false);
  async function confirm() {
    if (!site) return;
    setBusy(true);
    try {
      await api.deleteWebsite(site.id);
      onDeleted(site.id);
    } catch (err) {
      onError((err as Error).message);
      onClose();
    } finally {
      setBusy(false);
    }
  }
  return (
    <Modal title="Delete website?" open={site !== null} onClose={onClose}>
      <p className="text-sm text-slate-600">
        <span className="font-medium text-slate-900">{site?.name}</span> ({site?.domainHost}) and its {site?.serverCount ?? 0} backend
        server(s) and metric history will be removed. Traffic for this host will stop being routed.
      </p>
      <div className="mt-5 flex justify-end gap-2">
        <Button variant="secondary" onClick={onClose}>
          Cancel
        </Button>
        <Button variant="danger" busy={busy} onClick={confirm}>
          Delete website
        </Button>
      </div>
    </Modal>
  );
}
