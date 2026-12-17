// Fires many pledges at the same need at the same moment and checks nobody over-pledged.
// Usage: node scripts/pledge-race.mjs <API_URL> <NEED_ID> [donors=100]
import { randomUUID } from 'node:crypto'

const [api, needId, donorsArg] = process.argv.slice(2)
if (!api || !needId) {
  console.error('Usage: node scripts/pledge-race.mjs <API_URL> <NEED_ID> [donors=100]')
  process.exit(1)
}
const donors = Number(donorsArg || 100)
const base = api.replace(/\/$/, '')

const before = await (await fetch(`${base}/needs/${needId}`)).json()
console.log(`Need: ${before.quantity} ${before.item} for ${before.org}. Still needed: ${before.remaining}`)
console.log(`Sending ${donors} pledges of 1 at the same time...`)

// A busy server can answer 429/5xx. Like a real phone on a bad network, the donor retries with the
// SAME idempotency key, so a retry can never turn into a second pledge.
let retries = 0
async function pledge(i) {
  const key = randomUUID()
  for (let attempt = 1; ; attempt++) {
    const r = await fetch(`${base}/needs/${needId}/pledges`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'idempotency-key': key },
      body: JSON.stringify({ donor: `Racer ${i + 1}`, quantity: 1 }),
    })
    if ((r.status !== 429 && r.status < 500) || attempt === 8) return r.status
    retries++
    await new Promise((ok) => setTimeout(ok, 100 * attempt + Math.random() * 200))
  }
}
const results = await Promise.all(Array.from({ length: donors }, (_, i) => pledge(i)))

const count = (s) => results.filter((x) => x === s).length
const after = await (await fetch(`${base}/needs/${needId}`)).json()
const pledgedSum = after.pledges.filter((p) => p.status !== 'CANCELLED').reduce((a, p) => a + p.quantity, 0)

console.log(`Retries after a busy answer: ${retries}`)
console.log(`Accepted (201): ${count(201)}   Refused, not enough left (409): ${count(409)}   Other: ${donors - count(201) - count(409)}`)
console.log(`After: pledged ${after.pledged} of ${after.quantity}, remaining ${after.remaining}`)
const ok = after.remaining >= 0 && after.pledged <= after.quantity && pledgedSum === after.pledged
console.log(ok ? 'OK: never over-pledged, and the pledge records add up exactly.' : 'PROBLEM: counts do not add up!')
process.exit(ok ? 0 : 1)
