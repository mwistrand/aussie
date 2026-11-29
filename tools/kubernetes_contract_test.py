import copy
import unittest

from kubernetes_contract import (
    ROOT,
    parse_yaml_documents,
    rollback_container_default,
    validate_config_map,
    validate_deployment,
    validate_network_policy,
)


DEPLOYMENT = """
apiVersion: apps/v1
kind: Deployment
metadata:
  name: aussie
spec:
  replicas: 3
  strategy:
    type: RollingUpdate
    rollingUpdate:
      maxUnavailable: 0
      maxSurge: 1
  template:
    spec:
      serviceAccountName: aussie
      terminationGracePeriodSeconds: 45
      securityContext:
        runAsNonRoot: true
        seccompProfile:
          type: RuntimeDefault
      topologySpreadConstraints:
        - maxSkew: 1
          topologyKey: topology.kubernetes.io/zone
          whenUnsatisfiable: DoNotSchedule
      containers:
        - name: aussie
          image: example/aussie@sha256:abc
          envFrom:
            - configMapRef:
                name: aussie
          env:
            - name: CASSANDRA_USERNAME
              valueFrom:
                secretKeyRef:
                  name: aussie-production-secrets
                  key: CASSANDRA_USERNAME
            - name: CASSANDRA_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: aussie-production-secrets
                  key: CASSANDRA_PASSWORD
            - name: REDIS_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: aussie-production-secrets
                  key: REDIS_PASSWORD
            - name: AUTH_ENCRYPTION_KEY
              valueFrom:
                secretKeyRef:
                  name: aussie-production-secrets
                  key: AUTH_ENCRYPTION_KEY
            - name: AUSSIE_AUTH_ROUTE_AUTH_JWS_SIGNING_KEY
              valueFrom:
                secretKeyRef:
                  name: aussie-production-secrets
                  key: AUSSIE_AUTH_ROUTE_AUTH_JWS_SIGNING_KEY
                  optional: true
          securityContext:
            allowPrivilegeEscalation: false
            readOnlyRootFilesystem: true
            capabilities:
              drop: [ALL]
          resources:
            requests:
              cpu: 500m
              memory: 1Gi
            limits:
              cpu: 2
              memory: 2Gi
          startupProbe:
            httpGet:
              path: /q/health/started
              port: http
          readinessProbe:
            httpGet:
              path: /q/health/ready
              port: http
          livenessProbe:
            httpGet:
              path: /q/health/live
              port: http
"""


class KubernetesContractTest(unittest.TestCase):

    def network_policy(self):
        return parse_yaml_documents(
            """
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: aussie
spec:
  policyTypes: [Ingress, Egress]
  ingress:
    - from:
        - namespaceSelector:
            matchLabels:
              aussie.network/ingress: "true"
        - namespaceSelector:
            matchLabels:
              aussie.network/monitoring: "true"
      ports:
        - protocol: TCP
          port: 8080
  egress:
    - to:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: kube-system
          podSelector:
            matchLabels:
              k8s-app: kube-dns
      ports:
        - protocol: UDP
          port: 53
        - protocol: TCP
          port: 53
    - to:
        - namespaceSelector:
            matchLabels:
              aussie.network/cassandra: "true"
      ports:
        - protocol: TCP
          port: 9042
    - to:
        - namespaceSelector:
            matchLabels:
              aussie.network/redis: "true"
      ports:
        - protocol: TCP
          port: 6379
    - to:
        - namespaceSelector:
            matchLabels:
              aussie.network/telemetry: "true"
      ports:
        - protocol: TCP
          port: 4317
"""
        )[0]

    def test_exact_replica_count_rejects_near_match(self):
        deployment = parse_yaml_documents(DEPLOYMENT)[0]
        deployment["spec"]["replicas"] = 30

        with self.assertRaises(AssertionError):
            validate_deployment(deployment)

    def test_overlay_security_change_is_rejected(self):
        deployment = parse_yaml_documents(DEPLOYMENT)[0]
        broken = copy.deepcopy(deployment)
        broken["spec"]["template"]["spec"]["securityContext"]["runAsNonRoot"] = False

        with self.assertRaises(AssertionError):
            validate_deployment(broken)

    def test_dependency_port_change_is_rejected(self):
        policy = self.network_policy()
        policy["spec"]["egress"][2]["ports"][0]["port"] = 6380

        with self.assertRaises(AssertionError):
            validate_network_policy(policy)

    def test_ingress_source_change_is_rejected(self):
        policy = self.network_policy()
        policy["spec"]["ingress"][0]["from"][0] = {
            "namespaceSelector": {"matchLabels": {"aussie.network/ingress": "false"}}
        }

        with self.assertRaises(AssertionError):
            validate_network_policy(policy)

    def test_tracing_must_be_enabled_in_the_production_config(self):
        config_map = {"data": self.production_config()}
        config_map["data"]["AUSSIE_TELEMETRY_TRACING_ENABLED"] = "false"

        with self.assertRaises(AssertionError):
            validate_config_map(config_map)

    def test_production_keyspace_creation_is_rejected(self):
        config_map = {"data": self.production_config()}
        config_map["data"]["CASSANDRA_CREATE_KEYSPACE"] = "true"

        with self.assertRaises(AssertionError):
            validate_config_map(config_map)

    def production_config(self):
        return {
            "QUARKUS_PROFILE": "prod",
            "AUSSIE_PRODUCTION_CONFIGURATION_VALIDATION_ENABLED": "true",
            "AUSSIE_STORAGE_REPOSITORY_PROVIDER": "cassandra",
            "AUSSIE_AUTH_STORAGE_PROVIDER": "cassandra",
            "AUSSIE_AUTH_ROLES_STORAGE_PROVIDER": "cassandra",
            "AUSSIE_TRANSLATION_CONFIG_STORAGE_PROVIDER": "cassandra",
            "AUSSIE_SESSION_STORAGE_PROVIDER": "redis",
            "AUSSIE_SESSION_ENABLED": "true",
            "AUSSIE_AUTH_PKCE_STORAGE_PROVIDER": "redis",
            "AUSSIE_AUTH_PKCE_ENABLED": "true",
            "AUSSIE_STORAGE_CACHE_PROVIDER": "redis",
            "AUSSIE_STORAGE_CACHE_ENABLED": "true",
            "AUSSIE_RATE_LIMITING_ENABLED": "true",
            "AUSSIE_RATE_LIMITING_REDIS_ENABLED": "true",
            "AUSSIE_RATE_LIMITING_FALLBACK_BEHAVIOR": "DENY",
            "AUSSIE_STORAGE_CASSANDRA_CONSISTENCY_LEVEL": "LOCAL_QUORUM",
            "CASSANDRA_RUN_MIGRATIONS": "false",
            "CASSANDRA_CREATE_KEYSPACE": "false",
            "AUSSIE_TELEMETRY_METRICS_ENABLED": "true",
            "AUSSIE_TELEMETRY_SECURITY_ENABLED": "true",
            "AUSSIE_TELEMETRY_ENABLED": "true",
            "AUSSIE_TELEMETRY_TRACING_ENABLED": "true",
            "OTEL_EXPORTER_OTLP_ENDPOINT": "http://collector:4317",
        }

    def test_probe_path_change_is_rejected(self):
        deployment = parse_yaml_documents(DEPLOYMENT)[0]
        broken = copy.deepcopy(deployment)
        broken["spec"]["template"]["spec"]["containers"][0]["readinessProbe"]["httpGet"]["path"] = "/health"

        with self.assertRaises(AssertionError):
            validate_deployment(broken)

    def test_container_env_cannot_override_protected_production_settings(self):
        deployment = parse_yaml_documents(DEPLOYMENT)[0]
        deployment["spec"]["template"]["spec"]["containers"][0]["env"].append(
            {"name": "CASSANDRA_RUN_MIGRATIONS", "value": "true"}
        )

        with self.assertRaises(AssertionError):
            validate_deployment(deployment)

    def test_qualification_bootstrap_serializes_schema_migrations(self):
        script = (ROOT / "tools/kubernetes_qualification.sh").read_text()

        self.assertIn("-e 's|replicas: 3|replicas: 1|'", script)
        self.assertIn("-e 's|minReplicas: 3|minReplicas: 1|'", script)
        self.assertIn('CASSANDRA_RUN_MIGRATIONS: \"true\"', script)
        self.assertIn("AUSSIE_AUTH_ROUTE_AUTH_JWS_SIGNING_KEY", script)

    def test_signing_key_reference_is_optional_but_still_contract_checked(self):
        deployment = parse_yaml_documents(DEPLOYMENT)[0]

        validate_deployment(deployment)
        deployment["spec"]["template"]["spec"]["containers"][0]["env"][-1]["valueFrom"]["secretKeyRef"][
            "optional"
        ] = False

        with self.assertRaises(AssertionError):
            validate_deployment(deployment)

    def test_qualification_fault_checks_are_specific_and_context_scoped(self):
        script = (ROOT / "tools/kubernetes_qualification.sh").read_text()

        self.assertIn('kubectl $context -n "$namespace" create --raw', script)
        self.assertNotIn("kubectl $context proxy", script)
        self.assertIn('test -n "$dns_timeout_after"', script)
        self.assertIn('awk -v before="$dns_timeout_before" -v after="$dns_timeout_after"', script)
        self.assertNotIn('dns_timeout_after="$(curl --fail --silent --show-error --noproxy', script)

    def test_qualification_secrets_use_a_restricted_env_file(self):
        script = (ROOT / "tools/kubernetes_qualification.sh").read_text()

        self.assertIn('qualification_secret_file="$(mktemp)"', script)
        self.assertIn('chmod 600 "$qualification_secret_file"', script)
        self.assertIn('--from-env-file="$qualification_secret_file"', script)
        self.assertIn('rm -f -- "$qualification_secret_file"', script)
        self.assertNotIn("--from-literal=AUSSIE_AUTH_ROUTE_AUTH_JWS_SIGNING_KEY=", script)

    def test_rollback_default_is_read_from_container_input(self):
        workflow = """      container:
        description: Container name in the Deployment
        required: true
        default: api
        type: string
      namespace:
        default: aussie
        type: string
"""

        self.assertEqual(rollback_container_default(workflow), "api")


if __name__ == "__main__":
    unittest.main()
