# ❄️ WarmDrive

Every winter, night shelters in North India put out the same message on WhatsApp groups: "we need blankets." People reply "I'll send 10", someone else says "I'll send 20", and nobody really knows how many are actually coming. Some shelters end up with a pile of blankets. The one across the city gets none.

WarmDrive is my fix for that. A shelter, hostel or outreach team posts what they need, like 50 blankets in Jaipur. Donors pledge what they can give. A volunteer marks each pledge as picked up and then delivered. Everyone sees the same live count, so you can tell which places still need help.

Made for WeMakeDevs Winter Hacks, 17–20 Dec 2026.

## The part I cared about most

The bug I wanted to avoid is two people pledging at the same moment. Say a shelter needs 50 and two donors each pledge 40 at the same second. If the app reads "50 left" for both and then writes, it accepts 80 blankets for a need of 50.

I've hit this exact bug before. In my payment ledger project, a load test found a double spend when 50 withdrawals ran at once. So this time I built it in from the start.

Every pledge is one DynamoDB transaction with two writes:

1. On the need: subtract the quantity, but only if `remaining >= quantity`.
2. On the pledge: save it, but only if this pledge id (the idempotency key) doesn't already exist.

Either both writes happen or neither does. Two donors can't both get the last blankets. A double click or a retried request can't pledge twice, because the second attempt just gets the first pledge back.

Picked up, delivered and cancelled work the same way. A pledge only moves if it's still in the status we expect. Delivering adds to the delivered count, and cancelling puts the items back.

To check it on the real deployment, `scripts/pledge-race.mjs` fires 100 pledges of one item at a need of 50, all at once. Exactly 50 should get through, and the records should add up.

## How it's built

```
React (Vite) on AWS Amplify
        │
        ▼
API Gateway (HTTP API, CORS, rate limits)
        │
        ▼
Lambda, Java 21 with SnapStart
        │  TransactWriteItems with condition checks
        ▼
DynamoDB: Needs table + Pledges table
```

Everything is in `template.yaml` and deployed with the AWS SAM CLI.

- **Lambda (Java 21):** the API. I picked Java because it's what I know best, and SnapStart keeps cold starts reasonable.
- **API Gateway:** routes, CORS, and a rate limit so nobody can spam pledges.
- **DynamoDB:** both tables are on demand, so it costs nothing while idle. Transactions are what make the counts trustworthy.
- **Amplify:** hosts the frontend.

## API

| Call | Who | What it does |
|---|---|---|
| `GET /needs` | anyone | lists needs with pledged, delivered and remaining |
| `GET /needs/{id}` | anyone | one need plus its pledges |
| `POST /needs/{id}/pledges` | anyone | pledge `{donor, quantity}`; needs an `Idempotency-Key` header |
| `POST /needs` | coordinator | add a need |
| `POST /needs/{id}/pledges/{pid}/status` | coordinator | move a pledge to `PICKED_UP`, `DELIVERED` or `CANCELLED` |

A pledge returns 201 when it's new, 200 if it's the same key again, and 409 with the remaining count if there isn't enough left.

Coordinator calls need a shared code in the `X-Coordinator-Code` header. It's simple, but it means random people can't mark things as delivered. Donor names are optional, and I don't store phone numbers or addresses.

## Running it on your laptop

No AWS account needed. The API runs with an in-memory store and some sample needs.

```bash
cd backend
mvn -q compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
java -cp target/classes:$(cat target/cp.txt) app.warmdrive.LocalServer   # API on :8787, coordinator code: local-coordinator

cd ../frontend
npm install && npm run dev
```

## Tests

```bash
mvn -f backend/pom.xml test
```

There are 22 tests covering:

- pledge rules, retries with the same key, and which status moves are allowed
- a race with 100 threads
- the exact DynamoDB requests and conditions, and what happens for each way a transaction can fail
- the HTTP layer

GitHub Actions runs them on every push.

## Deploying

```bash
sam build
sam deploy --guided      # asks for a CoordinatorCode, prints the ApiUrl
node scripts/pledge-race.mjs <ApiUrl> <needId> 100
```

The frontend runs on Amplify Hosting. I build it with `VITE_API_URL` set to the API URL and upload `frontend/dist` as a manual deploy. Then I deploy the API again with `AllowedOrigins` set to the Amplify URL, so browsers on other sites can't call it.

Live: https://main.d3loomiur0pm2u.amplifyapp.com

When I first ran the race against real DynamoDB, two things showed up that never happened locally. Some transactions came back as `TransactionConflict`, because many donors were hitting the same need at the same moment. The store now retries those, which is safe since the stock check runs again on every try. And a new AWS account can only run 10 Lambdas at once, so the rest got 503s. Clients retry those with the same idempotency key. In the end, 100 donors raced for 25 units and exactly 25 got through.

## AI tools

I used Claude Code while building this, mostly for scaffolding and first drafts. I ran, tested and reviewed everything, and I can walk through any part of it.
