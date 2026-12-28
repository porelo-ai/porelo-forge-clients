# Forge client common

`org.fuin.porelo:porelo-forge-client-common` holds what every forge client needs to say why a call failed: the forge's
answer in one format, and a copy of a transport's failure that shows no credential. It knows no forge and sends nothing.

- **It depends on [http](../http/README.md), Jackson and JSpecify alone**, and never on a client.
- **`ForgeAnswer`** holds an answer's status, error code, message and wait; `rendered()` gives them as one line, such as
  `HTTP 429 (code: message), retry after 30 s`.
- **`ForgeWords.clean`** hides the values lent to a call and a URL's user information as `***`, turns control, format
  and line separator characters into spaces and cuts a text to 1000 code points.
- **`ScrubbedFailure.of`** copies a failure with its causes and suppressed failures: each link keeps its class name and
  stack trace, and its message is cleaned. The copy holds at most 100 links.
