const BASE = (import.meta.env.VITE_API_URL || 'http://127.0.0.1:8787').replace(/\/$/, '')

async function request(path, { method = 'GET', body, headers = {} } = {}) {
  const res = await fetch(BASE + path, {
    method,
    headers: { 'content-type': 'application/json', ...headers },
    body: body ? JSON.stringify(body) : undefined,
  })
  const data = await res.json().catch(() => ({}))
  if (!res.ok) {
    const err = new Error(data.error || `Request failed (${res.status})`)
    err.status = res.status
    err.data = data
    throw err
  }
  return { status: res.status, data }
}

export const api = {
  listNeeds: () => request('/needs').then((r) => r.data.needs),
  getNeed: (id) => request(`/needs/${id}`).then((r) => r.data),
  // The key is made once per pledge form, so a double click or a network retry can't pledge twice.
  pledge: (needId, key, donor, quantity) =>
    request(`/needs/${needId}/pledges`, {
      method: 'POST',
      headers: { 'idempotency-key': key },
      body: { donor, quantity },
    }),
  createNeed: (code, need) =>
    request('/needs', { method: 'POST', headers: { 'x-coordinator-code': code }, body: need }).then((r) => r.data),
  advance: (code, needId, pledgeId, status) =>
    request(`/needs/${needId}/pledges/${pledgeId}/status`, {
      method: 'POST',
      headers: { 'x-coordinator-code': code },
      body: { status },
    }).then((r) => r.data),
}
