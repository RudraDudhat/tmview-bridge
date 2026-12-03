# TMview Live Data Bridge (Java 17)

Two GET endpoints on AWS Lambda + API Gateway, fetching live from TMview through a rotating proxy.

## Build and run locally (2 requests to TMview at most)
    mvn -q package
    export PROXY_URLS='http://USER-session-{session}:PASS@gateway.provider.com:8000'
    java -cp target/tmview-bridge.jar bridge.Handler nike 1

## Deploy
    aws secretsmanager create-secret --name tmview-bridge/proxy-urls --secret-string "$PROXY_URLS"
    mvn -q package && sam deploy --guided      # prints BaseUrl
    curl "$BASE/health"
    curl "$BASE/search?q=nike&page=1"

## Design notes
- Rotation: random proxy from `PROXY_URLS` and a fresh `{session}` id per request; failed attempts retry on a new exit IP.
- Gentle: one TMview request per call, 1s/2s backoff, max 3 attempts, API throttled to 1 rps, concurrency 2.
- No proxy configured means a 502, never a direct call from the datacenter IP.
- No caching, no storage, no secrets in the repo.
