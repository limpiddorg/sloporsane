# Shared Android push relay on Kubernetes

This chart installs the [Go relay](../../../integrations/push/README.md) independently
of `sos-remote`. Use a dedicated namespace. The Android app and daemon currently
target `https://push.limpidd.com`. Changing the Ingress host alone does not
redirect the clients.

Requirements: Traefik with the `websecure` entrypoint and Middleware CRD,
cert-manager with an HTTP-01 ClusterIssuer, a NetworkPolicy-capable CNI, CoreDNS
and a default RWO storage class that allows UID/GID 65532 to write the volume.
Check the controller selectors in `values.yaml` and the network ranges in
`templates/network.yaml` against your cluster. The relay needs public HTTPS
egress to Google, not access to the Kubernetes API.

Build the relay from the repository root and supply a versioned image available
to the target node. The image must not contain credentials. Prepare the service
account as described in the relay guide. Keep it outside the checkout in a private directory.

```sh
kubectl create namespace sos-push
kubectl -n sos-push create secret generic sos-push-credentials \
  --from-file=firebase.json=/private/path/firebase.json
helm upgrade --install sos-push deployment/k8s/push -n sos-push --wait \
  --set-string image="$RELAY_IMAGE" --set ingress.controllerNamespace=infra
kubectl -n sos-push wait --for=condition=Ready certificate/sos-push-tls --timeout=5m
```

For a preloaded image, use `imagePullPolicy: Never` and set `nodeSelector` to
the node holding the image. Keep the image available there across restarts.
When using local storage, moving to another node requires moving the data too.
The single replica uses `Recreate` so two writers never share the SQLite file.
Helm retains the PVC on uninstall. Protect it and its backups as device tokens
are sensitive. Rotate credentials by replacing the Secret and restarting the
Deployment. Never include credentials in Helm values or logs.

Follow the [phone setup and verification steps](../../../integrations/mobile/PUSH_NOTIFICATIONS.md#setup)
after the certificate is ready. A TCP readiness check only confirms that the
relay is listening, not that Google accepted a delivery.
