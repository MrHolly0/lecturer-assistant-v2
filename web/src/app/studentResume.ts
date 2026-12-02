const KEY = "la_student_resume_v1";
const CODE_PATTERN = /^[A-Z0-9]{4,12}$/;

export interface StudentResumeReceipt {
  joinCode: string;
  participantToken: string;
  userId?: string;
}

const guestKey = (code: string) => `${KEY}:guest:${code}`;

export function readStudentResume(
  joinCode?: string,
  userId?: string | null
): StudentResumeReceipt | null {
  try {
    const latest = parseStudentResume(localStorage.getItem(KEY), joinCode, userId);
    if (latest || !joinCode) return latest;
    return parseStudentResume(localStorage.getItem(guestKey(joinCode)), joinCode, null);
  } catch {
    return null;
  }
}

export function parseStudentResume(
  raw: string | null,
  joinCode?: string,
  userId?: string | null
): StudentResumeReceipt | null {
  try {
    if (!raw) return null;
    const value = JSON.parse(raw) as Partial<StudentResumeReceipt>;
    const belongsToRequestedUser =
      userId === undefined ||
      (userId === null
        ? value.userId === undefined
        : value.userId === undefined || value.userId === userId);
    if (
      typeof value.joinCode !== "string" ||
      !CODE_PATTERN.test(value.joinCode) ||
      typeof value.participantToken !== "string" ||
      value.participantToken.length < 20 ||
      !belongsToRequestedUser ||
      (joinCode && value.joinCode !== joinCode)
    )
      return null;
    return value as StudentResumeReceipt;
  } catch {
    return null;
  }
}

export function storeStudentResume(receipt: StudentResumeReceipt): void {
  try {
    const previousGuest = parseStudentResume(localStorage.getItem(KEY), undefined, null);
    if (previousGuest && previousGuest.joinCode !== receipt.joinCode) {
      localStorage.setItem(guestKey(previousGuest.joinCode), JSON.stringify(previousGuest));
    }
    const value = JSON.stringify(receipt);
    if (!receipt.userId) localStorage.setItem(guestKey(receipt.joinCode), value);
    else localStorage.removeItem(guestKey(receipt.joinCode));
    localStorage.setItem(KEY, value);
  } catch {
    // The current tab can still continue when the WebView denies persistent storage.
  }
}

export function clearStudentResume(joinCode: string, userId?: string | null): void {
  try {
    if (parseStudentResume(localStorage.getItem(KEY), joinCode, userId))
      localStorage.removeItem(KEY);
    localStorage.removeItem(guestKey(joinCode));
  } catch {
    // Storage may be unavailable in a private WebView.
  }
}

function tabTokenKey(joinCode: string, userId: string | null): string {
  return userId === null
    ? `student-session:${joinCode}:guest`
    : `student-session:${joinCode}:user:${encodeURIComponent(userId)}`;
}

export function readTabStudentToken(joinCode: string, userId: string | null = null): string | null {
  try {
    return sessionStorage.getItem(tabTokenKey(joinCode, userId));
  } catch {
    return null;
  }
}

export function storeTabStudentToken(
  joinCode: string,
  token: string,
  userId: string | null = null
): void {
  try {
    sessionStorage.setItem(tabTokenKey(joinCode, userId), token);
    if (userId !== null) {
      sessionStorage.removeItem(tabTokenKey(joinCode, null));
      sessionStorage.removeItem(`student-session:${joinCode}`);
    }
  } catch {
    // Persistent receipt and MAX identity can still restore the lecture.
  }
}

export function voluntarilyLeftStudentSession(
  joinCode: string,
  userId: string | null = null
): boolean {
  try {
    return sessionStorage.getItem(`${tabTokenKey(joinCode, userId)}:left`) === "true";
  } catch {
    return false;
  }
}
export function markStudentSessionLeft(
  joinCode: string,
  left: boolean,
  userId: string | null = null
): void {
  try {
    const key = `${tabTokenKey(joinCode, userId)}:left`;
    if (left) sessionStorage.setItem(key, "true");
    else sessionStorage.removeItem(key);
  } catch {
    /* Joining and leaving still work without WebView storage. */
  }
}
