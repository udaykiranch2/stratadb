# TCP protocol version 1

Integers use network byte order. A frame begins with a signed 32-bit body length. The 10-byte header inside the body is `version:u8=1, code:u8, requestId:i64`. The server echoes the request ID. The body limit is 1,049,626 bytes, including the header.

A text field is `length:i32, UTF-8 bytes[length]`. Keys are 1 to 1,024 encoded bytes and must contain a non-blank character. Values may be empty and are capped at 1,048,576 bytes. A 64-bit nonnegative TTL is measured in milliseconds. Zero means no expiry.

| Request code | Operation | Fields after header | Success |
|---:|---|---|---|
| 1 | PUT | key text, TTL i64, value text | OK with empty response text |
| 2 | GET | key text | OK with value text, or NOT_FOUND |
| 3 | DELETE | key text | OK with empty text, or NOT_FOUND |
| 4 | PING | empty | OK with `PONG` |
| 5 | STATS | empty | OK with readable storage and network counters |

Responses put the status in the header code field and always carry one text field. Statuses are `0 OK`, `1 NOT_FOUND`, `2 BAD_REQUEST`, and `3 STORAGE_ERROR`. `NOT_FOUND` carries empty text. A complete malformed body receives `BAD_REQUEST`. Bad frame lengths, truncated frames, expired I/O deadlines, and admission-limit violations close the connection. Clients should reconnect after a transport failure and treat the outcome of an unanswered mutation as uncertain.
