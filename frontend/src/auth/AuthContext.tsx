import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { useNavigate } from 'react-router-dom';
import { setUnauthorizedHandler, tokenStore } from '../api/client';
import { api } from '../api/endpoints';
import type { AuthResponse, Customer, Role } from '../api/types';

const CUSTOMER_KEY = 'smartlb.customer';
const EXPIRES_KEY = 'smartlb.expiresAt';

interface AuthState {
  customer: Customer | null;
  /** From the login/register response (`customer.role`); null when signed out. */
  role: Role | null;
  isAdmin: boolean;
  isAuthenticated: boolean;
  /** True after a 401 ended the session (shown on the login page). */
  sessionExpired: boolean;
  login: (email: string, password: string) => Promise<void>;
  register: (name: string, email: string, password: string) => Promise<void>;
  logout: () => void;
}

const AuthContext = createContext<AuthState | null>(null);

function readStoredCustomer(): Customer | null {
  const raw = localStorage.getItem(CUSTOMER_KEY);
  if (!raw) return null;
  try {
    return JSON.parse(raw) as Customer;
  } catch {
    return null;
  }
}

/** A token past its expiresAt is dropped on load instead of waiting for the first 401. */
function hasLiveToken(): boolean {
  if (!tokenStore.get()) return false;
  const exp = localStorage.getItem(EXPIRES_KEY);
  if (exp && Date.parse(exp) <= Date.now()) {
    clearSession();
    return false;
  }
  return true;
}

function clearSession() {
  tokenStore.clear();
  localStorage.removeItem(CUSTOMER_KEY);
  localStorage.removeItem(EXPIRES_KEY);
}

export function AuthProvider({ children }: { children: ReactNode }) {
  const navigate = useNavigate();
  const [authed, setAuthed] = useState<boolean>(hasLiveToken);
  const [sessionExpired, setSessionExpired] = useState(false);
  const [customer, setCustomer] = useState<Customer | null>(() => (hasLiveToken() ? readStoredCustomer() : null));

  const accept = useCallback((res: AuthResponse) => {
    tokenStore.set(res.accessToken);
    localStorage.setItem(CUSTOMER_KEY, JSON.stringify(res.customer));
    localStorage.setItem(EXPIRES_KEY, res.expiresAt);
    setCustomer(res.customer);
    setSessionExpired(false);
    setAuthed(true);
  }, []);

  const logout = useCallback(() => {
    clearSession();
    setCustomer(null);
    setSessionExpired(false);
    setAuthed(false);
    navigate('/login', { replace: true });
  }, [navigate]);

  // Any authenticated call answering 401 ends the session; <RequireAuth> then sends the user to /login.
  useEffect(() => {
    setUnauthorizedHandler(() => {
      clearSession();
      setCustomer(null);
      setSessionExpired(true);
      setAuthed(false);
    });
    return () => setUnauthorizedHandler(null);
  }, []);

  const value = useMemo<AuthState>(
    () => ({
      customer,
      role: authed ? (customer?.role ?? null) : null,
      isAdmin: authed && customer?.role === 'ADMIN',
      isAuthenticated: authed,
      sessionExpired,
      login: async (email, password) => accept(await api.login(email, password)),
      register: async (name, email, password) => accept(await api.register(name, email, password)),
      logout,
    }),
    [customer, authed, sessionExpired, accept, logout],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthState {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error('useAuth must be used inside <AuthProvider>');
  return ctx;
}
