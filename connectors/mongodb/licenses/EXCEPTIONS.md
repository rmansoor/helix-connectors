# Licence records for this package

Every jar in lib/ has its licence text here, named after the jar. The MongoDB Java driver is Apache-2.0; its own
list of third-party parts is mongodb-driver-THIRD-PARTY-NOTICES.txt (from
https://github.com/mongodb/mongo-java-driver/blob/r5.17.0/THIRD-PARTY-NOTICES). One of them is under an ASF
Category B licence:

| Part | Where | Licence taken | Other option not taken | Why it may ship |
|---|---|---|---|---|
| com.mongodb.annotations Immutable, NotThreadSafe and ThreadSafe (from Java Concurrency in Practice, jcip.net, unmodified annotations) | in mongodb-driver-core-5.17.0.jar (MongoDB Java driver, Apache-2.0) | CC-BY-2.5 | none | Category B, unmodified third-party parts inside a vendor's own Apache-2.0 driver, recorded (user decision 2026-12-22, CWBA-641); text in CC-BY-2.5.txt |

Also recorded, permissive: the TLS channel code in mongodb-driver-core (com.mongodb.internal.connection.tlschannel,
from github.com/marianobarrios/tls-channel) is MIT; its notice is item 6 of mongodb-driver-THIRD-PARTY-NOTICES.txt.
The other items there are Apache-2.0.
