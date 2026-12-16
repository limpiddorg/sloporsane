# ReviewDocument to HTML

```sh
node integrations/web/frontend/tasks.mjs install
node integrations/web/frontend/render-review.mjs review.json review.html
```

The input is one [`ReviewDocument`](src/lib/review-document.ts) JSON object, not
a daemon reply or `sos-local-review` manifest. The same renderer is available as
`renderReviewDocument(review, css)` for callers that supply their own embedded CSS.
The CLI creates a new file without overwriting an existing one.

Supply prepared Git comparisons, evidence, and optional result captures. If
providing `analysis.architecture`, its inline SVG markup must come from a trusted
renderer; the converter does not sanitize SVG or infer graph relationships.
Remove private data before passing it in. The converter does not fetch files,
run Git, execute tests, call a model, or use the SOS daemon.
