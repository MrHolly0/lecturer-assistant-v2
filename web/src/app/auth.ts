const KEY = "la_auth";

export interface StoredAuth {
  accessToken: string;
  refreshMode?: "max";
  accountId?: string;
}

export function getStoredAuth(): StoredAuth | null {
  try {
    const raw = sessionStorage.getItem(KEY);
    if (!raw) return null;
    const auth = JSON.parse(raw) as StoredAuth;
    if (!auth.accountId && auth.accessToken) {
      // Older browser sessions only stored the token. Its subject is a comparison
      // hint for refresh. The server independently verifies all credentials.
      const payload = auth.accessToken.split(".")[1];
      if (payload) {
        const { sub } = JSON.parse(atob(payload.replace(/-/g, "+").replace(/_/g, "/")));
        if (typeof sub === "string" && sub) auth.accountId = sub;
      }
    }
    return auth;
  } catch {
    return null;
  }
}

export function setStoredAuth(auth: StoredAuth): void {
  sessionStorage.setItem(KEY, JSON.stringify(auth));
}

export function clearStoredAuth(): void {
  sessionStorage.removeItem(KEY);
}

export function expireStoredAuth(): void {
  const rejected = getStoredAuth();
  if (!rejected) return;
  clearStoredAuth();
  window.dispatchEvent(
    new CustomEvent("auth:expired", { detail: { refreshMode: rejected.refreshMode } })
  );
}
