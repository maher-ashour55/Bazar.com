# Lab 1 purchase failure window

Order first reads Catalog for availability, then requests Catalog's conditional atomic decrement. Another purchase can consume the last copy between these calls. A rejected decrement leaves the orders database untouched.

Catalog commits its stock change before Order writes the purchase record. If the decrement response is lost or times out, Order cannot know whether stock changed. If the decrement succeeds and the local Order transaction fails, stock may be lower without an order record. The purchase returns an error in either case. An operator should check the two stores before retrying an ambiguous purchase. There is no automatic decrement retry or stock compensation in this Lab 1 flow. The local SQLite transaction covers Order persistence; cross-service recovery is separate Lab 2 work.

The description above remains the behavior of the default Lab 1 mode. In opt-in Lab 2 Order replication, a durable operation journal retains the uncertain decrement checkpoint, records confirmed Catalog outcomes when available, and resumes local persistence or peer apply without decrementing again. A crash before confirmation is durable remains ambiguous and requires Catalog reconciliation by default. See [Order replication recovery](order-replication-recovery.md).
