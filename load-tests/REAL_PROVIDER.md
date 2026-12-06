# Real provider tests

PayPal stub servers are removed. Load/fault harnesses must use the real PayPal Sandbox API

- `PAYPAL_BASE_URL=https://api-m.sandbox.paypal.com`
- sandbox client id/secret and webhook id from the environment; never commit them
- fault injection (`paypal-timeout`, `paypal-5xx`, capture hold) cannot be reproduced with the real API; those experiments are retired, not silently mocked
- unit/integration tests may still use `MockWebServer` for protocol-level contract tests; that is a test double, not a load-test provider

Stub-based harnesses (`load-tests/payment-failover`, `load-tests/chaos`, `load-tests/multi-instance`) exit 2 until rewritten for the real API
