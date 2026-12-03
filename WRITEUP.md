Take-Home Write-up - Rudra Dudhat, Charusat university

Status: Both endpoints are deployed and working. Submitted about <N> minutes
after the deadline. I used Claude to write most of the code; I built, tested
and deployed it myself.

a. Finding the data endpoint
The HTML of /tmview/ is a JavaScript app shell with no results. In Chrome
DevTools > Network > Fetch/XHR, searching "nike" shows a POST that returns
the results as JSON. I saw a request named "results" (POST, status 200) whose Response tab had the
trademark list as JSON, with a "tradeMarks" array and a "totalResults" count.
I copied its URL and Payload into my server code.
My server sends:
- POST https://www.tmdn.org/tmview/api/search/results?translate=true
- Headers: Content-Type: application/json, Accept: application/json,
  a browser User-Agent, Origin and Referer set to tmdn.org/tmview
- Body: {"page":"1","pageSize":"30","criteria":"C","basicSearch":"nike",
  "fields":["ST13","tmName","tmOffice","applicationNumber",
  "applicationDate","tradeMarkStatus","niceClass","applicantName"]}
- Cookies/token: none were needed. The code loads the home page once to
  collect cookies only if the POST returns 401/403; this never triggered.

b. What broke first
- Proxy auth failed with "too many authentication attempts": I had left a
  placeholder password in the proxy URL. Fixed by using the real credentials.
- Java blocks Basic auth on HTTPS proxy tunnels by default, so the code
  clears jdk.http.auth.tunneling.disabledSchemes before creating the client.
- Non-Latin applicant names showed as "?" in my Windows terminal; the
  deployed JSON is correct UTF-8.

c. Proxy
Webshare free plan (10 shared datacenter IPs), rotating endpoint
p.webshare.io:80, chosen because it is free and rotates per request.
Each attempt builds a new client; failures retry on a new IP after 1s/2s.
Evidence: /health returned 191.96.254.138, 198.23.243.226 and 198.46.161.42
on different calls; none are AWS addresses. I did not test calling TMview
directly from AWS, so I can't claim it is blocked.

d. Deployment and secrets
AWS Lambda (Java 17, one shaded jar) with a public Function URL, region
ap-southeast-2. The proxy URL is a Lambda environment variable; it is not in
the code or the repo.

e. Limitations and next steps
- egress_ip in /search comes from a separate IP-echo call. Because the proxy
  rotates per request, the TMview call may exit from a different proxy IP.
  Fix: sticky sessions so both calls share one IP.
- Only 10 datacenter IPs; a residential pool would be more robust.
- Function URL instead of API Gateway, so no rate limiting on my endpoint.
- No automated tests; some marks come back with empty nice_classes and I
  have not checked why.
- First call after idle takes several seconds (Java cold start).