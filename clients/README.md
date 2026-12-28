# Forge clients

The published libraries speak each forge's own API and have no dependency on Porelo contracts.
[forgejo](forgejo/README.md) covers the Forgejo operations needed for reviews and builds.
[github](github/README.md) covers GitHub reviews, check runs, Actions and account access.
[github-test](github-test/README.md) is a local fake GitHub for other repositories' tests, answering as the GitHub client asks.
[http](http/README.md) sends a request and tells an observer of it, for the clients and for any other caller.
[common](common/README.md) says what a forge answered to a failed call, in one format for every client.
