// Only a committed revision crosses the window boundary. The receiver reads public slide data.
function openChannel(code: string) {
  try {
    return new BroadcastChannel(`lecturer-projection:${code.trim().toUpperCase()}`);
  } catch {
    return null;
  }
}

export function publishProjectionRevision(code: string, version: number) {
  const channel = openChannel(code);
  if (!channel) return;
  try {
    channel.postMessage(version);
  } finally {
    channel.close();
  }
}

export function listenForProjectionRevision(code: string, onRevision: (version: number) => void) {
  const channel = openChannel(code);
  if (channel) {
    channel.onmessage = ({ data }) => {
      if (Number.isSafeInteger(data) && data >= 0) onRevision(data);
    };
  }
  return () => channel?.close();
}
