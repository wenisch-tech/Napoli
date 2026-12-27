export class ApiError extends Error {
  constructor(message: string, readonly status: number) {
    super(message);
  }
}

function csrfToken(): string {
  const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]*)/);
  return match ? decodeURIComponent(match[1]!) : '';
}

async function failure(response: Response): Promise<ApiError> {
  const problem = await response.json().catch(() => null) as { message?: string } | null;
  return new ApiError(problem?.message || `The request failed with status ${response.status}.`, response.status);
}

async function send(path: string, options: { method?: string; body?: unknown; signal?: AbortSignal }, accept: string): Promise<Response> {
  const method = options.method ?? 'GET';
  const headers: Record<string, string> = { Accept: accept };
  if (method !== 'GET') {
    if (!csrfToken()) await fetch('/api/session/options');
    headers['X-XSRF-TOKEN'] = csrfToken();
  }
  if (options.body !== undefined) headers['Content-Type'] = 'application/json';

  let response: Response;
  try {
    response = await fetch(path, {
      method,
      headers,
      signal: options.signal,
      body: options.body === undefined ? undefined : JSON.stringify(options.body)
    });
  } catch {
    throw new ApiError('Napoli cannot be reached. Check your connection.', 0);
  }
  if (!response.ok) throw await failure(response);
  return response;
}

export async function api<T>(path: string, options: { method?: string; body?: unknown } = {}): Promise<T> {
  const response = await send(path, options, 'application/json');
  return response.status === 204 ? undefined as T : await response.json() as T;
}

/** Posts and hands on each server-sent event of the answer as it arrives. */
export async function events(path: string, body: unknown, on: (event: string, data: unknown) => void): Promise<void> {
  const response = await send(path, { method: 'POST', body }, 'text/event-stream, application/json');
  const reader = response.body!.pipeThrough(new TextDecoderStream()).getReader();
  let held = '';
  for (;;) {
    const { done, value } = await reader.read().catch(() => {
      throw new ApiError('The connection to Napoli broke off.', 0);
    });
    if (done) return;
    held += value;
    let end: number;
    while ((end = held.indexOf('\n\n')) >= 0) {
      const lines = held.slice(0, end).split('\n');
      held = held.slice(end + 2);
      const event = lines.find(l => l.startsWith('event: '))?.slice(7);
      const data = lines.find(l => l.startsWith('data: '))?.slice(6);
      if (event && data) on(event, JSON.parse(data));
    }
  }
}
