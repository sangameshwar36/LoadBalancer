import { useEffect, useRef, useState } from 'react';
import { API_BASE_URL, isGatewayReachable, onGatewayConnectivity, pingGateway } from '../api/client';
import { Button } from './ui';
import { useToast } from './Toast';

/** How often the banner probes the gateway while it is unreachable. */
export const RECONNECT_MS = 5_000;

/**
 * Sticky banner shown while backend-gateway cannot be reached (network error, or 502/503/504 from a proxy in
 * front of it). It keeps probing `/actuator/health` and, once the gateway answers, hides itself and shows a
 * "reconnected" toast. Pages keep their last data on screen meanwhile.
 */
export function GatewayStatusBanner() {
  const [reachable, setReachable] = useState(isGatewayReachable);
  const [checking, setChecking] = useState(false);
  const toast = useToast();
  const wasDown = useRef(!reachable);

  useEffect(
    () =>
      onGatewayConnectivity((up) => {
        setReachable(up);
        if (up && wasDown.current) toast.show('success', 'Reconnected to backend-gateway', 'Live data is updating again.');
        wasDown.current = !up;
      }),
    [toast],
  );

  useEffect(() => {
    if (reachable) return;
    const ctrl = new AbortController();
    const timer = window.setInterval(() => {
      pingGateway(ctrl.signal).catch(() => {});
    }, RECONNECT_MS);
    return () => {
      window.clearInterval(timer);
      ctrl.abort();
    };
  }, [reachable]);

  if (reachable) return null;

  async function retry() {
    setChecking(true);
    try {
      await pingGateway();
    } finally {
      setChecking(false);
    }
  }

  return (
    <div role="alert" className="border-b border-amber-200 bg-amber-50">
      <div className="mx-auto flex max-w-7xl flex-wrap items-center justify-between gap-3 px-4 py-2.5 text-sm text-amber-900 sm:px-6">
        <p>
          <span className="font-semibold">Can't reach backend-gateway</span> at <span className="font-mono">{API_BASE_URL}</span>. The figures below
          may be out of date; SmartLB-AI retries every {RECONNECT_MS / 1000} s and refreshes as soon as the gateway is back.
        </p>
        <Button variant="secondary" className="px-2.5 py-1.5 text-xs" busy={checking} onClick={retry}>
          Retry now
        </Button>
      </div>
    </div>
  );
}
