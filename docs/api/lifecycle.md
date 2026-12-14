# Deprecation and sunset

Service teams can announce deprecation and retire resources using an optional
`lifecycle` object on a service or any endpoint:

```yaml
lifecycle:
  deprecation: "2027-01-01T00:00:00Z"
  sunset: "2027-07-01T00:00:00Z"
  documentation: https://docs.example.com/migrate-v2
endpoints:
  - path: /api/users
    methods: [GET]
    visibility: PUBLIC
    lifecycle:
      sunset: "2027-04-01T00:00:00Z"
```

Each field is optional. Datetimes must be ISO-8601 with a UTC offset (`Z` or,
for example, `-06:00`). Documentation must be an absolute HTTP(S) URL.
Endpoint fields override service fields individually; omitted fields inherit.
An empty endpoint lifecycle does not disable the service lifecycle.

Registration rejects a sunset before its effective deprecation, endpoint
sunsets after the service sunset, and endpoint deprecation after the service
deprecation or sunset. Equal dates are allowed. Validation includes inherited
fields: an earlier endpoint sunset may require an earlier endpoint deprecation.
Past dates are accepted, allowing teams to register resources already retired.

Aussie sends lifecycle headers immediately, including dates in the future:

```http
Deprecation: @1798761600
Sunset: Thu, 01 Jul 2027 00:00:00 GMT
Link: <https://docs.example.com/migrate-v2>; rel="deprecation sunset"
```

`Deprecation` uses a structured date (Unix seconds prefixed with `@`) per
[RFC 9745](https://www.rfc-editor.org/rfc/rfc9745.html). `Sunset` uses a GMT HTTP
date per [RFC 8594](https://www.rfc-editor.org/rfc/rfc8594.html). The documentation
link follows [RFC 8288](https://www.rfc-editor.org/rfc/rfc8288.html), with
`deprecation`, `sunset`, or both relations according to the effective dates.
A documentation-only lifecycle uses the `deprecation` relation. Existing upstream
Link values are preserved; configured dates override upstream lifecycle headers.
Browser clients need `Deprecation`, `Sunset`, and `Link` in CORS `exposedHeaders`
to read these headers from JavaScript.

Deprecation alone changes no routing behavior. At or after the effective sunset,
Aussie returns **410 Gone** with a problem document and lifecycle headers without
contacting the upstream. This applies to gateway and service-ID routes, HTTP
methods including HEAD and OPTIONS, and new WebSocket upgrade requests. Existing
WebSocket sessions and in-flight requests are not terminated. The service
lifecycle also applies to undeclared paths when transparent service-ID routing
is enabled. Unmatched routes keep their existing not-found behavior.

The demo config (`demo/aussie-service.json`) announces service retirement on
July 1, 2027, with `/api/users` retiring earlier on April 1. Update or remove
these dates to continue using the demo after those deadlines.
