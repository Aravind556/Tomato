# Tomato Live: architecture

Order dispatch and live-tracking backend for a food-delivery platform: Spring Boot (Java 21), Postgres 16, Redis 7.

## System overview

![Clients call one Spring Boot app; Postgres holds the orders, Redis the positions, queue and live updates](docs/architecture.svg)

- **Postgres is the source of truth.** Orders, offers, rider load and the event log live there, and its constraints enforce the safety rules.
- **Redis holds what is fast and replaceable:** rider positions, the dispatch queue, live updates and rate limits. If a queued job is lost, a check every 5 seconds finds the waiting order in Postgres and queues it again.
- **Dispatch never runs inside a request.** Marking an order READY only queues a job.
- **Modules** are packages of one app: `orders`, `payments`, `dispatch`, `riders`, `tracking`, `support`, `events`, `auth`, `admin`, `eval`.

## How an order gets its rider

```mermaid
sequenceDiagram
    autonumber
    participant K as Restaurant
    participant A as Order API
    participant Q as Redis
    participant W as Dispatch worker
    participant P as Postgres
    participant R as Rider

    K->>A: status = READY
    A->>P: save the status
    A-->>K: 200
    A->>Q: queue a dispatch job (after the commit)
    Q->>W: job
    W->>Q: nearest riders within 3, 5, then 8 km
    W->>P: which of them are online with a free slot?
    W->>P: lock the order, reserve a slot, save a 30 s offer
    R->>A: my offers?
    A-->>R: the offer
    alt accepts within 30 s
        R->>A: accept
        A->>P: offer ACCEPTED if still pending and not expired, set the order's rider
        A-->>R: 200, assigned
    else declines
        R->>A: decline
        A->>P: offer DECLINED, free the slot
        A->>Q: queue the order again, next rider
    else no answer
        W->>P: sweep every second: offer EXPIRED, free the slot
        W->>Q: queue the order again, next rider
        R->>A: accept (too late)
        A-->>R: 409 OFFER_EXPIRED
    end
```

If no rider is free, the search runs again after 5 seconds. A rider who declined or ignored an order is not asked about it again for 2 minutes.

## Order states

```mermaid
stateDiagram-v2
    direction LR
    [*] --> PLACED
    PLACED --> ACCEPTED: restaurant, only if paid
    ACCEPTED --> READY: restaurant
    READY --> PICKED_UP: assigned rider
    PICKED_UP --> DELIVERED: assigned rider
    PLACED --> CANCELLED: customer or restaurant
    ACCEPTED --> CANCELLED: restaurant
    READY --> CANCELLED: admin only
    DELIVERED --> [*]
    CANCELLED --> [*]
```

Admins can also make every move shown. Anything else is refused with 409 `ILLEGAL_TRANSITION`. A cancelled order withdraws its open offer and frees the rider's slot.

## Data model

```mermaid
erDiagram
    users ||--o| restaurants : "is"
    users ||--o| riders : "is"
    users ||--o{ orders : "places"
    restaurants ||--o{ orders : "cooks"
    riders |o--o{ orders : "carries"
    orders ||--o{ offers : "is offered in"
    riders ||--o{ offers : "receives"
    orders ||--|{ order_events : "logs"
    orders ||--o{ payment_events : "is paid by"

    users {
        uuid id PK
        text role "CUSTOMER, RESTAURANT, RIDER, ADMIN"
    }
    restaurants {
        uuid id PK
        float lat_lng "position"
        int prep_minutes
    }
    riders {
        uuid id PK
        int capacity
        int active_load "orders carried"
        int pending_offers "slots reserved"
        bool online
    }
    orders {
        uuid id PK
        uuid rider_id FK "empty until accepted"
        text status
        text payment_status
        numeric total
        numeric surge_multiplier
        text idempotency_key
        timestamptz promised_at
    }
    offers {
        uuid id PK
        text status "PENDING, ACCEPTED, DECLINED, EXPIRED, CANCELLED"
        bool batched
        timestamptz expires_at
    }
    order_events {
        bigint seq "write order"
        text type
        jsonb payload
    }
    payment_events {
        text event_id PK
        numeric amount
        text outcome
    }
```

The database enforces the rules that matter most:

| Rule | Enforced by |
|---|---|
| No order goes to two riders | Unique index: one `ACCEPTED` offer per order |
| An order has one open offer at a time | Unique index: one `PENDING` offer per order |
| No rider is over capacity | Check: `active_load + pending_offers <= capacity` |
| No duplicate orders | Unique `(customer_id, idempotency_key)` |
| No payment is applied twice | `payment_events.event_id` is the primary key |

Rider positions are not in Postgres. Redis holds them in a geo index (`riders:geo`), with the time of each rider's last ping next to it.

## Decisions and tradeoffs

### Surge areas are calculated by each server and kept in memory

**Decision.** Every 10 seconds, each app server works out which areas are busy and keeps the result in its own memory. The inputs are shared: waiting orders and free riders come from Postgres, rider positions from Redis. Servers therefore reach the same answer without coordinating. When an order is created, its surge multiplier is read from memory and saved with the order, so an order's price never changes afterwards.

**Why.** Creating an order needs no extra Redis call for its price, and pricing keeps working through a short Redis outage. The service is deployed as a single server, where a shared copy would add a dependency and no benefit.

**What it costs with several servers.**

- Servers refresh at different moments, so for up to about 10 seconds two of them can charge different delivery fees in the same area.
- A restarted server charges the normal fee (1.0×) until its first refresh, about 10 seconds after it starts.
- Every server repeats the same calculation.
- If refreshes keep failing, a server uses its last result for up to 30 seconds, then goes back to 1.0×.

**When to change it.** Before running more than one server: one server would calculate the busy areas and publish them to Redis, and all servers would read that copy. Prices would then match everywhere, at the cost of one Redis read per order and a fallback for when Redis is down.

### An order is offered to one rider at a time

**Decision.** When food is ready, only the nearest free rider sees the order and has 30 seconds to accept. If the rider declines, the next one is asked immediately. If the rider does not answer, the next one is asked when the 30 seconds are over.

**Why.** The requirement is to offer the order to the nearest available rider, who has 30 seconds before it moves on. With one live offer per order, a rider who accepts in time always gets the order. The database can enforce the rule with a single unique index.

**What it costs.** A rider who ignores an offer holds the order for up to 30 seconds. There is no final limit either: the search continues until a rider accepts or an admin cancels the order.

**Alternatives.**

- *Ask several riders at once and let the first accept win.* An ignored offer costs less time. But each offer reserves one of the rider's slots, so busy periods get worse, and a rider can accept in time and still lose the order.
- *Match many orders with many riders at short intervals.* This uses riders better in a busy city, but each order waits for the next round.
- *Start looking for a rider before the food is ready.* This hides the waiting time, but it needs a good prediction of the cooking time.

### AI support answers are checked, and there is always an answer without the AI

**Decision.** Delay reasons come from fixed rules, not from the AI. The AI (Groq) only writes the sentence. It reads the order through tools that are tied to the one order the customer is allowed to see. Before its text is sent, a checker compares it with the order: the status, the arrival time (within 2 minutes), every other number, whether the order is late, paid or has a rider, and the reason given for a delay. If anything does not match, the customer gets a fixed sentence filled with the same data.

**Why.** A language model can be wrong or be talked into saying something false. An instruction in the prompt lowers that risk; a check on the output does not depend on the model obeying. The fixed sentence also covers an outage or a used-up quota.

**What it costs.**

- The checker is strict, so some correct answers are thrown away and replaced by the plainer fixed sentence.
- It works on English wording. An answer in another language is replaced by the English sentence.
- It looks for known wordings. A false statement phrased in an unusual way, without a status word or number, could get through.
- Follow-up questions work because the last 10 messages about an order are kept in the server's memory for 30 minutes. A restart forgets them, and a second server would not share them; the follow-up is then answered without that context. They are only context: every question reads the order again, and the check uses the new data.
- The customer's question goes to Groq as typed, so anything personal written in it goes too. We add no names, ids, addresses or coordinates.
