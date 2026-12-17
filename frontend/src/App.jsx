import { useCallback, useEffect, useState } from 'react'
import { api } from './api.js'

const NEXT = { PLEDGED: ['PICKED_UP', 'CANCELLED'], PICKED_UP: ['DELIVERED'] }
const LABEL = { PICKED_UP: 'Mark picked up', DELIVERED: 'Mark delivered', CANCELLED: 'Cancel' }

function Progress({ need }) {
  const pct = (n) => `${Math.min(100, (n / need.quantity) * 100)}%`
  return (
    <div className="progress" aria-label={`${need.pledged} of ${need.quantity} pledged, ${need.delivered} delivered`}>
      <div className="bar pledged" style={{ width: pct(need.pledged) }} />
      <div className="bar delivered" style={{ width: pct(need.delivered) }} />
    </div>
  )
}

function PledgeForm({ need, onDone }) {
  const [key] = useState(() => crypto.randomUUID())
  const [donor, setDonor] = useState('')
  const [quantity, setQuantity] = useState(Math.min(5, need.remaining))
  const [busy, setBusy] = useState(false)
  const [message, setMessage] = useState(null)

  async function submit(e) {
    e.preventDefault()
    setBusy(true)
    setMessage(null)
    try {
      await api.pledge(need.id, key, donor, Number(quantity))
      onDone(`Thank you! ${quantity} ${need.item.toLowerCase()} pledged to ${need.org}.`)
    } catch (err) {
      setMessage(err.status === 409 ? `Someone got there first: only ${err.data.remaining} still needed.` : err.message)
      setBusy(false)
    }
  }

  return (
    <form className="pledge-form" onSubmit={submit}>
      <label>
        Your name <span className="muted">(optional)</span>
        <input value={donor} maxLength={80} onChange={(e) => setDonor(e.target.value)} placeholder="Anonymous" />
      </label>
      <label>
        How many?
        <input type="number" min={1} max={need.remaining} value={quantity}
          onChange={(e) => setQuantity(e.target.value)} required />
      </label>
      <button disabled={busy}>{busy ? 'Pledging…' : 'Pledge'}</button>
      {message && <p className="error">{message}</p>}
    </form>
  )
}

function NeedCard({ need, coordinatorCode, onChange, onToast }) {
  const [open, setOpen] = useState(false)
  const [pledges, setPledges] = useState(null)
  const done = need.remaining === 0

  const loadPledges = useCallback(async () => {
    setPledges((await api.getNeed(need.id)).pledges)
  }, [need.id])

  useEffect(() => {
    if (coordinatorCode) loadPledges()
  }, [coordinatorCode, loadPledges, need])

  async function move(pledge, status) {
    try {
      await api.advance(coordinatorCode, need.id, pledge.id, status)
      onChange()
    } catch (err) {
      onToast(err.message)
    }
  }

  return (
    <article className={`card ${done ? 'done' : ''}`}>
      <header>
        <h2>{need.item}</h2>
        <span className="city">📍 {need.city}</span>
      </header>
      <p className="org">{need.org}</p>
      <Progress need={need} />
      <p className="counts">
        <strong>{need.pledged}</strong> of {need.quantity} pledged · <strong>{need.delivered}</strong> delivered
        {!done && <> · <span className="left">{need.remaining} still needed</span></>}
      </p>
      {done ? (
        <p className="full">✅ Fully pledged. Thank you!</p>
      ) : open ? (
        <PledgeForm need={need} onDone={(msg) => { setOpen(false); onToast(msg); onChange() }} />
      ) : (
        <button onClick={() => setOpen(true)}>I can help</button>
      )}
      {coordinatorCode && pledges && pledges.length > 0 && (
        <ul className="pledges">
          {pledges.map((p) => (
            <li key={p.id}>
              <span>{p.donor} · {p.quantity}</span>
              <span className={`status ${p.status.toLowerCase()}`}>{p.status.replace('_', ' ')}</span>
              {(NEXT[p.status] || []).map((s) => (
                <button key={s} className="small" onClick={() => move(p, s)}>{LABEL[s]}</button>
              ))}
            </li>
          ))}
        </ul>
      )}
    </article>
  )
}

function NewNeed({ code, onCreated, onToast }) {
  const [form, setForm] = useState({ org: '', city: '', item: '', quantity: 10 })
  const set = (k) => (e) => setForm({ ...form, [k]: e.target.value })
  async function submit(e) {
    e.preventDefault()
    try {
      await api.createNeed(code, { ...form, quantity: Number(form.quantity) })
      setForm({ org: '', city: '', item: '', quantity: 10 })
      onCreated()
    } catch (err) {
      onToast(err.message)
    }
  }
  return (
    <form className="new-need" onSubmit={submit}>
      <input placeholder="Shelter / hostel / NGO" value={form.org} onChange={set('org')} required maxLength={80} />
      <input placeholder="City" value={form.city} onChange={set('city')} required maxLength={80} />
      <input placeholder="Item, e.g. Blankets" value={form.item} onChange={set('item')} required maxLength={80} />
      <input type="number" min={1} max={10000} value={form.quantity} onChange={set('quantity')} required />
      <button>Post need</button>
    </form>
  )
}

export default function App() {
  const [needs, setNeeds] = useState(null)
  const [error, setError] = useState(null)
  const [toast, setToast] = useState(null)
  const [code, setCode] = useState('')
  const [codeInput, setCodeInput] = useState('')
  const [showCoordinator, setShowCoordinator] = useState(false)

  const load = useCallback(async () => {
    try {
      setNeeds(await api.listNeeds())
      setError(null)
    } catch {
      setError('Could not reach WarmDrive. Check your connection and try again.')
    }
  }, [])

  useEffect(() => {
    load()
    const t = setInterval(load, 5000) // live progress while people pledge
    return () => clearInterval(t)
  }, [load])

  useEffect(() => {
    if (!toast) return
    const t = setTimeout(() => setToast(null), 4000)
    return () => clearTimeout(t)
  }, [toast])

  const totals = (needs || []).reduce(
    (acc, n) => ({ pledged: acc.pledged + n.pledged, delivered: acc.delivered + n.delivered }),
    { pledged: 0, delivered: 0 })

  return (
    <main>
      <section className="hero">
        <h1>❄️ WarmDrive</h1>
        <p>Shelters, hostels and outreach teams post what they need for the cold. You pledge what you can give. Volunteers pick it up and deliver it.</p>
        <p className="totals"><strong>{totals.pledged}</strong> items pledged · <strong>{totals.delivered}</strong> delivered so far</p>
      </section>

      {error && <p className="error banner">{error}</p>}
      {toast && <p className="toast" role="status">{toast}</p>}

      <section className="grid">
        {needs === null && !error && <p className="muted">Loading needs…</p>}
        {needs?.length === 0 && <p className="muted">No needs posted yet.</p>}
        {needs?.map((n) => (
          <NeedCard key={n.id} need={n} coordinatorCode={code} onChange={load} onToast={setToast} />
        ))}
      </section>

      <footer>
        {code ? (
          <div className="coordinator">
            <h3>Coordinator</h3>
            <NewNeed code={code} onCreated={load} onToast={setToast} />
            <button className="link" onClick={() => setCode('')}>Leave coordinator mode</button>
          </div>
        ) : showCoordinator ? (
          <form className="code-form" onSubmit={(e) => { e.preventDefault(); setCode(codeInput); setCodeInput('') }}>
            <input type="password" placeholder="Coordinator code" value={codeInput}
              onChange={(e) => setCodeInput(e.target.value)} autoComplete="off" />
            <button>Enter</button>
          </form>
        ) : (
          <button className="link" onClick={() => setShowCoordinator(true)}>I'm a coordinator</button>
        )}
        <p className="muted">Built for WeMakeDevs Winter Hacks · AWS Lambda, API Gateway, DynamoDB</p>
      </footer>
    </main>
  )
}
