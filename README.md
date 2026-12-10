# Java Maven App CI/CD on AWS EKS — Jenkins, ECR, Helm and ALB Ingress

A Jenkins pipeline that builds a Spring Boot (Java/Maven) application, packages it as an OCI image with Podman, pushes it to Amazon ECR and deploys it to an AWS EKS cluster with Helm. The app is published over HTTPS through an **Ingress** served by the **AWS Load Balancer Controller** (an ALB). **ExternalDNS** publishes the hostname in Route 53, and the TLS certificate is discovered from ACM automatically. After every successful deployment, the pipeline bumps the application version in `pom.xml` and commits it back to GitHub.

The demo app is not the point. What this repo shows is the plumbing around it: IAM roles for in-cluster components defined with the cluster through EKS Pod Identity, so the app pipeline makes no IAM calls; L7 routing with an ALB that sends traffic straight to pod IPs; DNS and certificates that follow the Ingress without manual steps; image tags that trace back to a build; a version bump that doesn't trigger another build; and a cluster config and teardown order shaped by real teardown failures.

## Technologies used

- **Cloud (AWS):** EKS, ECR, Application Load Balancer, ACM, Route 53, IAM (roles, policies, access keys), EKS Pod Identity, EKS access entries, STS
- **Infrastructure as Code:** eksctl (`ClusterConfig`, applied as CloudFormation stacks)
- **Containers & Kubernetes:** Podman (Docker-compatible), Kubernetes, Helm, Ingress (`IngressClass`, `IngressClassParams`), AWS Load Balancer Controller, ExternalDNS, Chainguard JRE base image
- **CI/CD:** Jenkins (declarative pipeline + `load`ed Groovy helper script), Git/GitHub
- **Build:** Java 17, Maven, Spring Boot
- **Tooling:** AWS CLI v2, kubectl, Bash

## Table of contents

- [Technologies used](#technologies-used)
- [Architecture](#architecture)
- [Repository layout](#repository-layout)
- [CI/CD pipeline (Jenkins)](#cicd-pipeline-jenkins)
- [Networking (Ingress)](#networking-ingress)
- [Infrastructure (eksctl)](#infrastructure-eksctl)
- [AWS access model](#aws-access-model)
- [Getting started](#getting-started)
- [Troubleshooting](#troubleshooting)
- [Security notes](#security-notes)
- [Known limitations / next steps](#known-limitations--next-steps)
- [Credits](#credits)

## Architecture

```
┌──────────────────────────────────── Jenkins ─────────────────────────────────────┐
│ init             temp kubeconfig, AWS account ID, EKS cluster check, app version │
│ compile          mvn clean package                                               │
│ container build  generate Containerfile, podman build ──── push ────> Amazon ECR │
│ prepare EKS      kubeconfig, Helm: AWS Load Balancer Controller                  │
│ deploy           helm upgrade --install java-maven (image + hostname)            │
│ version bump     pom.xml -> next minor, git push [skip ci]                       │
└─────────────────────────────────────────┬────────────────────────────────────────┘
                                          │ Helm releases
                                          v
┌────────────────────────────── EKS cluster (eksctl) ──────────────────────────────┐
│ kube-system   aws-load-balancer-controller   watches Ingress, manages the ALB    │
│ external-dns  external-dns                   watches Ingress, manages Route 53   │
│ java-maven    Ingress (class lbc-ext-ic) -> Service (ClusterIP) -> Pod :8080     │
└──────────────────────────────────────────────────────────────────────────────────┘

users ──> https://<host> ──> Route 53 record ──> ALB :80 / :443 (ACM cert) ──> pod IPs
```

**Design intent:** one pipeline takes the code all the way to a reachable HTTPS endpoint. The cluster comes from `eksctl`, together with every IAM role used inside it. AWS permissions inside the cluster go through **EKS Pod Identity**: the VPC CNI, ExternalDNS and the load balancer controller each get their own IAM role, bound to their own service account. The pipeline installs the load balancer controller with Helm and deploys the app, both idempotently, so a freshly created cluster is ready after the first build. Nodes pull images from ECR with their instance role, so no registry secrets exist inside Kubernetes.

## Repository layout

| Path | Purpose |
|---|---|
| `src/`, `pom.xml` | The Spring Boot application and its Maven build |
| `Jenkinsfile` | Declarative pipeline: stage order and all settings (AWS region, cluster name, ECR repo, namespace, controller chart version, hostname, credential IDs) |
| `utils.groovy` | Pipeline step logic, loaded with `load` from the `Jenkinsfile` |
| `helm-chart/` | Helm chart for the app: `Deployment`, `ClusterIP` `Service`, `Ingress`, plus the `IngressClass` and `IngressClassParams` it uses |
| `eksctl/cluster.yaml` | `eksctl` `ClusterConfig` for the cluster the pipeline deploys to, including the ExternalDNS add-on and the Pod Identity roles for in-cluster components |

## CI/CD pipeline (Jenkins)

The step logic lives in [`utils.groovy`](utils.groovy) and is loaded with `load` in the `init` stage. It is not a Jenkins Shared Library: those are for code reused across many repos, and these steps only make sense for this project, so they are versioned together with the `Jenkinsfile`.

Stages, in order:

1. **init:**
   - Points `KUBECONFIG` at a file in the build's temporary directory and looks up the AWS account ID with STS.
   - Checks that the target cluster exists (`aws eks describe-cluster`). If the check fails, the build stops right away instead of failing at deploy time after the image has been built and pushed.
   - Reads the app version from `pom.xml` with `mvn help:evaluate`, dropping the `-SNAPSHOT` suffix (`1.1.0-SNAPSHOT` → `1.1.0`).
2. **Compile Application Code:** `mvn clean package` compiles, runs the tests and builds the Spring Boot JAR.
3. **Container build:**
   - Generates a `Containerfile` during the build. It uses a minimal Chainguard JRE base image, copies in the JAR, and labels the image with the Git commit (`org.opencontainers.image.commit`). The file is created fresh on every run and is listed in `.gitignore`, so it never goes stale against the JAR name.
   - Builds the ECR registry address from the account ID, so nothing account-specific is hardcoded.
   - Creates the ECR repository if needed (errors are ignored, see [Known limitations](#known-limitations--next-steps)), logs Podman in to ECR with a token from `aws ecr get-login-password`, builds the image, pushes it, then removes the local copy.
   - Tags the image `<app-version>-jbn<build-number>` (for example `1.1.0-jbn42`), so every image in ECR traces back to the Jenkins build that produced it.
4. **Prepare EKS:** makes sure the AWS Load Balancer Controller is in place. The stage is safe to run on every build:
   - Writes the cluster's kubeconfig to the temporary file.
   - Installs or upgrades the controller with `helm upgrade --install --wait`. The chart version is pinned (`LBC_CHART_VERSION`), and `keepTLSSecret=true` keeps the controller's webhook certificate from being regenerated on every upgrade.
   - The controller's IAM permissions are not set up here. They come from the Pod Identity association in `cluster.yaml` (see [Infrastructure](#infrastructure-eksctl)), so the Helm release only has to use the service account name that association expects, `aws-load-balancer-controller` in `kube-system`.
5. **Deploy chart to EKS:** stamps the chart's `appVersion` with the image tag (`<app-version>-jbn<build-number>`), then runs `helm upgrade --install --wait` with the new image and the public hostname (`--set image=...`, `--set projectHost=...`). `--wait` holds the stage until the new pod is ready, so a deployment that never comes up (e.g. an image that can't be pulled) fails the build before the version bump.
6. **Version bump:** sets the next minor version in `pom.xml` (`1.1.0-SNAPSHOT` → `1.2.0-SNAPSHOT`) with `build-helper:parse-version` and `versions:set`. This runs only after a successful deployment, so a failed build never consumes a version number.
7. **Git update for version bump:** commits `pom.xml` as the CI identity and pushes it back to the branch the build came from.

A `post { always { ... } }` block deletes the kubeconfig and logs Podman out of ECR after every build, whether the build passed or failed, so no cluster or registry credentials stay on the Jenkins agent.

**One build at a time.** `disableConcurrentBuilds()` queues a new build until the running one finishes. Builds share the cluster and the branch, so two at once would run Helm against the same releases and push conflicting version bumps.

**Avoiding a build loop.** The bump commit pushed by the pipeline would normally trigger the pipeline again. Its message carries `[skip ci]`, and the job's Git SCM is set to *Polling ignores commits with certain messages* using the pattern `(?s).*\[skip ci\].*`, so polling skips the pipeline's own commits.

**Jenkins prerequisites:**

- On the agent: AWS CLI v2, Helm, Podman, Git
- Plugins: Pipeline, Git (provides the `gitUsernamePassword` binding, with a Git tool named `Default`), Credentials Binding
- Global tool configuration: a Maven installation named `Maven` (the `tools { maven 'Maven' }` block)

## Networking (Ingress)

Traffic path: **user → Route 53 record → ALB (HTTP :80 / HTTPS :443) → pod IP :8080**.

| Piece | What it does |
|---|---|
| `IngressClassParams` `lbc-ext-params` | Sets `scheme: internet-facing` and `targetType: ip` once, for every Ingress of this class. The controller creates *internal* ALBs by default, so without this the app would only be reachable from inside the VPC. |
| `IngressClass` `lbc-ext-ic` | Links Ingresses to the AWS Load Balancer Controller (`ingress.k8s.aws/alb`) and to the params above. |
| `Ingress` `java-ingress` | One rule for `{{ .Values.projectHost }}`, path `/` → `java-maven-app-svc:80`. `listen-ports` opens HTTP 80 and HTTPS 443 on the ALB. |
| `Service` `java-maven-app-svc` | `ClusterIP`, port 80 → container port 8080. |

**Why `ip` targets and a `ClusterIP` Service.** With `targetType: ip`, the ALB registers the pods' own IP addresses as targets. That works because the VPC CNI gives every pod a real VPC address. Traffic skips the node port and the kube-proxy hop, and the Service doesn't need to be `NodePort` or `LoadBalancer`. With `instance` targets, the ALB would send traffic to a node port instead.

**Why the Service is no longer `type: LoadBalancer`.** Before the Ingress, a `LoadBalancer` Service gave the app a Classic Load Balancer with a TCP (layer 4) listener. Keeping it would add a second, unused load balancer. Also, once the controller is installed, it takes over new `LoadBalancer` Services and creates an internal NLB for them by default.

**Certificates.** No certificate ARN is configured. The controller finds the certificate by matching the Ingress rule's `host` against ACM, and attaches it to the HTTPS listener. A certificate covering the hostname must exist in ACM in the cluster's region.

**DNS.** The ExternalDNS add-on watches the Ingress and creates the Route 53 record for the host, pointing at the ALB. With `policy: sync`, it also deletes the record when the Ingress is removed (with `upsert-only` it would only create and update).

## Infrastructure (eksctl)

[`eksctl/cluster.yaml`](eksctl/cluster.yaml) defines the cluster:

- EKS 1.37 in `us-east-1`, one managed node group of 2 × `t3.small` with SSH using the `devops-key` key pair
- `disableDefaultAddons: true` with the add-ons listed explicitly: `eks-pod-identity-agent`, `vpc-cni`, `kube-proxy`, `coredns`, `external-dns`
- **Pod Identity for add-ons** (`addons[].podIdentityAssociations`):
  - `vpc-cni` gets `AmazonEKS_CNI_Policy` through the `aws-node` service account, so the CNI's AWS permissions are scoped to that service account instead of relying on the node instance role.
  - `external-dns` gets an inline policy allowing it to change records in Route 53 hosted zones and list zones and records.
- **Pod Identity for the AWS Load Balancer Controller** (`iam.podIdentityAssociations`): the controller isn't an EKS add-on (the pipeline installs it with Helm), so its association lives in the top-level `iam` section. It binds `kube-system/aws-load-balancer-controller` to a role that eksctl creates, with the controller project's published `iam_policy.json` for v3.7.1 as an inline policy. `createServiceAccount` stays `false`: Helm creates and owns the service account.
- **CoreDNS without a PodDisruptionBudget:** a lesson from tearing down earlier clusters (see [Troubleshooting](#troubleshooting))

**Why the controller's IAM setup is here and not in the pipeline.** An earlier version of the pipeline created the controller's policy, role and Pod Identity association itself, right before installing the chart. That had three problems:

- **A timing race.** EKS adds credentials to a pod only when the pod is created, and only if the association has already taken effect. Associations are eventually consistent (AWS documents delays of several seconds after a successful API call), and no API reports when one has taken effect. A controller pod created inside that window starts without Pod Identity credentials and keeps running that way until it is recreated. Created with the cluster, the association exists minutes before Helm creates the pod.
- **Too much power for an app pipeline.** Creating roles and associations needs `iam:CreateRole`, `iam:AttachRolePolicy`, `iam:PassRole` and more on the CI identity.
- **Leftovers.** Roles and policies the pipeline created survived cluster deletion. eksctl creates its roles through CloudFormation and deletes them with the cluster.

The trade-off: the inline policy is no longer tied to `LBC_CHART_VERSION`. When the chart version changes, the policy in `cluster.yaml` has to be replaced with the `iam_policy.json` of the matching controller release (the chart's `appVersion`). The comment on `LBC_CHART_VERSION` in the `Jenkinsfile` points to `cluster.yaml`, and `cluster.yaml` records the URL and version the policy was copied from.

The controller itself is installed by the pipeline (stage 4). Only its IAM side is in `cluster.yaml`.

The cluster name `test-cluster` must match `EKS_CLUSTER_NAME` in the `Jenkinsfile`. The pipeline expects the cluster to exist already; it doesn't create it.

## AWS access model

The pipeline runs as one IAM identity whose access key is stored in Jenkins. Two separate layers decide what it can do: AWS IAM for AWS API calls, and EKS access entries for the Kubernetes API.

**AWS API calls the pipeline makes:**

| Stage | Calls |
|---|---|
| init, Prepare EKS | `sts:GetCallerIdentity`, `eks:DescribeCluster` |
| Container build | ECR: create repository, get login token, push image |

The pipeline makes no IAM calls. Every IAM role used inside the cluster is created by `eksctl`, so those rights belong to whoever creates the cluster, not to the CI identity.

**Kubernetes access.** Installing the controller creates cluster-wide resources (CRDs, cluster roles, webhooks, and its own `alb` `IngressClass`), and the app chart adds the cluster-scoped `IngressClass` `lbc-ext-ic` and its `IngressClassParams`, so the identity needs cluster-admin rights. The identity that creates the cluster gets this by default, so when Jenkins uses those same credentials nothing extra is needed. A *different* identity can still fetch a kubeconfig, but every Helm call to the Kubernetes API is denied: being able to find the cluster doesn't give rights inside it. In that case, add the identity to the cluster's access entries (type `Standard`) with the `AmazonEKSClusterAdminPolicy` access policy.

## Getting started

**Prerequisites outside this repo:**

- A Route 53 hosted zone for the domain of `PROJECT_HOST` (set in the `Jenkinsfile`)
- An ACM certificate in `us-east-1` that covers that hostname
- An EC2 key pair named `devops-key` in the region, or edit the `ssh` block in `cluster.yaml`

**Before the first run,** check the `environment` block of the `Jenkinsfile`, and set at least `PROJECT_HOST` to a hostname in your own zone. Also check `AWS_REGION`, `EKS_CLUSTER_NAME`, `ECR_REPO_NAME`, `APP_NAMESPACE`, `LBC_CHART_VERSION`, the credential IDs and the CI commit identity.

1. **Create the cluster:**

   ```bash
   eksctl create cluster -f eksctl/cluster.yaml
   ```

2. **Create the Jenkins credentials.** The AWS key should belong to the identity that created the cluster, or to one that has been given access as described in [AWS access model](#aws-access-model).

   | Credential ID | Type | Purpose |
   |---|---|---|
   | `aws-jenkins-access-key` | Username with password: username = `AWS_ACCESS_KEY_ID`, password = `AWS_SECRET_ACCESS_KEY`, *Treat username as secret* checked | AWS CLI calls (STS, ECR, EKS) |
   | `git-pat-asgmt-11` | Username with password: GitHub username + Personal Access Token | Pushes the version-bump commit to GitHub |

3. **Create a Pipeline job** with *Pipeline script from SCM* pointing at this repo, enable *Poll SCM*, and add the *Polling ignores commits with certain messages* behaviour with `(?s).*\[skip ci\].*`.

4. **Run the job, then check the result:**

   ```bash
   aws eks update-kubeconfig --name test-cluster --region us-east-1
   kubectl get ingress -n java-maven       # ADDRESS shows the ALB's DNS name
   # then browse to https://<PROJECT_HOST>; the DNS record can take a few minutes to appear
   ```

**Teardown.** Order matters. The controller puts a finalizer on the Ingress and only removes it once the ALB is deleted. If the controller disappears first, the Ingress hangs in `Terminating`, and the ALB and its security groups are left behind in the VPC. So remove the app first, while the controller and ExternalDNS are still running:

```bash
helm uninstall java-maven -n java-maven
kubectl get ingress -n java-maven         # wait until it is gone (ALB deleted)
# give ExternalDNS a minute to delete the Route 53 record, then:
eksctl delete cluster -f eksctl/cluster.yaml
```

Every IAM role the cluster uses (node group, VPC CNI, ExternalDNS, load balancer controller) is created by `eksctl` through CloudFormation and deleted with the cluster. After a teardown, this returns `[]`:

```bash
aws iam list-roles --query "Roles[?contains(RoleName,'test-cluster')].RoleName"
```

## Troubleshooting

**`eksctl delete cluster` hangs forever on "N pods are unevictable from node ..."**

`eksctl` cordons every node in the node group up front, then drains them one at a time. On a small cluster (e.g. 2 nodes, one `coredns` replica per node) this deadlocks against the CoreDNS `PodDisruptionBudget`: evicting the replica on the node being drained is only allowed if the other replica is `Ready`, but that other replica can never reschedule because every node is already cordoned. The `PodDisruptionBudget` ends up reporting `ALLOWED DISRUPTIONS: 0`, and `eksctl` retries indefinitely.

Fix: since the cluster is being torn down anyway, delete the PDB so eviction can proceed. The running `eksctl delete` picks this up on its next retry:

```bash
kubectl delete pdb coredns -n kube-system
```

The current [`cluster.yaml`](eksctl/cluster.yaml) avoids the problem from the start by disabling the CoreDNS PDB. `kubectl get pdb -A` confirms that none exists.

**`eksctl delete cluster` leaves the ALB and its security groups behind, and the VPC can't be deleted**

This happens when the cluster is deleted while the app's Ingress still exists. The ALB, its target groups and its security groups were created by the load balancer controller, and only the controller deletes them, when the Ingress that asked for them is removed. Deleting the cluster removes the controller first, so nothing is left to delete them. They still sit in the cluster's VPC, so the VPC can't be deleted. For the same reason, ExternalDNS never removes the Route 53 record.

Fix: delete the leftovers by hand, in the AWS console or with the CLI, in this order:

1. the `k8s-…` load balancer,
2. its target groups,
3. the security groups tagged `elbv2.k8s.aws/cluster`,
4. the leftover record in Route 53.

The order matters because AWS won't delete a target group while the load balancer's listeners still use it, or a security group while the load balancer's network interfaces still use it.

Then run `eksctl delete cluster` again so the remaining CloudFormation stacks, including the VPC, finish deleting. If you delete the VPC by hand instead, the stack that owned it stays in `DELETE_FAILED` and blocks the next `eksctl create cluster` with the same name. Check with `aws cloudformation list-stacks --region us-east-1 --stack-status-filter DELETE_FAILED` and delete any stack it lists; with its resources gone, the delete goes straight through. To avoid it, follow the teardown order in [Getting started](#getting-started): `helm uninstall java-maven` first, then delete the cluster once the Ingress is gone.

## Security notes

- The app is served over HTTPS with an ACM certificate on the ALB.
- In-cluster AWS access uses EKS Pod Identity. The load balancer controller, ExternalDNS and the VPC CNI each have their own IAM role, bound to their own service account, so no static AWS keys exist in the cluster.
- The CI identity needs no IAM permissions. All IAM roles are created with the cluster by `eksctl`, not by the pipeline.
- No registry credentials exist in the cluster. Nodes pull from ECR with their instance role.
- AWS keys are stored as a Jenkins credential and only exposed inside `withCredentials` blocks. *Treat username as secret* masks the access key ID in build logs as well as the secret key.
- The kubeconfig lives in the build's temporary directory and is deleted after every build, pass or fail.
- The GitHub push uses a Personal Access Token stored as a Jenkins credential. It is bound only for the push step, through the Git plugin's `gitUsernamePassword` binding.
- Shell tracing is turned off (`set +x`) around `podman login` so the ECR token isn't echoed into the console log.
- The app runs on a minimal Chainguard JRE base image.

## Known limitations / next steps

- **The controller install still lives in the app pipeline:** its IAM side moved to `cluster.yaml`, but the pipeline still installs the controller with Helm, so the CI identity needs cluster-admin rights in Kubernetes. In production, the cluster and its platform components would be managed with Terraform (or CloudFormation). For the app pipeline to get by with namespace-only rights, the `IngressClass` and `IngressClassParams` would also have to move out of the app chart, since both are cluster-scoped.
- **Controller upgrades are manual:** `LBC_CHART_VERSION` and the inline policy in `cluster.yaml` have to be bumped together, by hand. On an existing cluster, the role's policy also has to be updated, and the new version's CRDs applied before the Helm upgrade, because `helm upgrade` doesn't upgrade the CRDs in a chart's `crds/` folder. On a long-lived cluster this belongs in the IaC workflow, not the app pipeline.
- **Long-lived access keys:** a production setup would replace the static key with a role (e.g. an instance profile on the Jenkins host, or OIDC federation).
- **No HTTP → HTTPS redirect:** both listeners forward to the app, so plain HTTP is still served.
- **ExternalDNS scope:** its policy allows changes in every hosted zone in the account, and no domain filter is set.
- **ECR token handling:** the token is held in a pipeline environment variable, which Jenkins doesn't mask, and passed to `podman login` with `-p`. `--password-stdin` would keep it off the command line.
- **Assumes the remote is named `origin`:** the push target is `GIT_BRANCH` with a leading `origin/` removed (`replaceFirst('^origin/', '')`), so branch names containing `/` work. With a differently named remote, the prefix would stay and the bump would go to a new branch with that name.
- **`create-repository || true`** ignores every error, not just "repository already exists", so a real permissions failure only shows up later at push time.
- **Unpinned base image:** `cgr.dev/chainguard/jre:latest` can change between builds. Pinning a digest would make builds reproducible.
- **Single replica, no probes, no resource requests** in the chart. Fine for a demo, not for production. Without a readiness probe, "ready" only means the container started, so `helm --wait` can't catch an app that starts and then fails.
- **No image scanning** before the push to ECR.

## Credits

- The application is a generic Spring Boot boilerplate. It exists only to give the pipeline something to build.
- The pipeline, Groovy helper script, Helm chart, eksctl cluster config and this documentation are my own work, built for the AWS EKS module of the [TechWorld with Nana DevOps Bootcamp](https://www.techworld-with-nana.com/devops-bootcamp).
