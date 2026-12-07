# Java Maven App CI/CD on AWS EKS — Jenkins, ECR and Helm

A Jenkins pipeline that builds a Spring Boot (Java/Maven) application, packages it as an OCI image with Podman, pushes it to Amazon ECR and deploys it to an AWS EKS cluster with Helm. After every successful deployment, the pipeline bumps the application version in `pom.xml` and commits it back to GitHub. The cluster is described in a single `eksctl` config file.

The demo app is not the point. What this repo shows is the plumbing around it: how Jenkins authenticates to AWS with a single IAM identity, why that identity needs both an IAM policy *and* an EKS access entry, how the image is tagged so each one traces back to a build, how the version bump avoids triggering another build, and how the cluster config was adjusted after a teardown deadlock.

## Technologies used

- **Cloud (AWS):** EKS, ECR, IAM (access keys, EKS access entries), EKS Pod Identity, STS, Elastic Load Balancing
- **Infrastructure as Code:** eksctl (`ClusterConfig`)
- **Containers & Kubernetes:** Podman (Docker-compatible), Kubernetes, Helm, Chainguard JRE base image
- **CI/CD:** Jenkins (declarative pipeline + `load`ed Groovy helper script), Git/GitHub
- **Build:** Java 17, Maven, Spring Boot
- **Tooling:** AWS CLI v2, kubectl, Bash

## Table of contents

- [Technologies used](#technologies-used)
- [Architecture](#architecture)
- [Repository layout](#repository-layout)
- [CI/CD pipeline (Jenkins)](#cicd-pipeline-jenkins)
- [AWS access model](#aws-access-model)
- [Deployment (Helm)](#deployment-helm)
- [Infrastructure (eksctl)](#infrastructure-eksctl)
- [Getting started](#getting-started)
- [Troubleshooting](#troubleshooting)
- [Security notes](#security-notes)
- [Known limitations / next steps](#known-limitations--next-steps)
- [Credits](#credits)

## Architecture

```
┌────────────────────────────────────────────────┐
│                    Jenkins                     │
│                                                │
│  checkout (GitHub) --> mvn clean package       │
│        |                                       │
│        v                                       │
│  generate Containerfile --> podman build       │
│        |                                       │        ┌────────────┐
│        v                                       │        │ Amazon ECR │
│  podman push ----------------------------------┼------->│            │
│        |                                       │        └─────┬──────┘
│        v                                       │              |
│  aws eks update-kubeconfig                     │              |
│        |                                       │              |
│        v                                       │              |
│  helm upgrade --install -----------------------┼---+          |
│        |                                       │   |          |
│        v                                       │   |          |
│  mvn versions:set (next minor)                 │   |          |
│        |                                       │   |          |
│        v                                       │   |          |
│  git push pom.xml  [skip ci]                   │   |          |
└────────────────────────────────────────────────┘   |          |
                                             Helm release   image pull
                                                     |     (node role)
                                                     v          v
┌────────────────────────────────────────────────────────────────────────┐
│                   AWS EKS  (provisioned with eksctl)                   │
│                                                                        │
│  namespace java-maven                                                  │
│    Helm release java-maven                                             │
│      Deployment java-maven-app-by-helm   (1 replica, port 8080)        │
│      Service    java-maven-app-svc       (type LoadBalancer)           │
│                     ^                                                  │
└─────────────────────┼──────────────────────────────────────────────────┘
                      |
            AWS load balancer  <-- users
```

**Design intent:** one pipeline takes the code all the way to a running release. The Jenkins IAM identity is the only AWS principal the pipeline uses. It is allowed to push images and read the cluster endpoint, and it is granted access to the Kubernetes API separately through an EKS access entry. The cluster pulls images using its node instance role, so no registry secrets exist inside Kubernetes. The app is exposed with a plain `LoadBalancer` Service. Ingress and Gateway API are left out on purpose to keep this project focused on the pipeline.

## Repository layout

| Path | Purpose |
|---|---|
| `src/`, `pom.xml` | The Spring Boot application and its Maven build |
| `Jenkinsfile` | Declarative pipeline: stage order and all environment settings (AWS region, cluster name, ECR repo, namespace, credential IDs) |
| `utils.groovy` | Pipeline step logic, loaded with `load` from the `Jenkinsfile` |
| `helm-chart/` | Helm chart for the app: one `Deployment` and one `Service` |
| `eksctl/cluster.yaml` | `eksctl` `ClusterConfig` for the test cluster the pipeline deploys to |

## CI/CD pipeline (Jenkins)

The step logic lives in [`utils.groovy`](utils.groovy) and is loaded with `load` in the `init` stage. It is not a Jenkins Shared Library: those are for code reused across many repos, and these steps only make sense for this project, so they are versioned together with the `Jenkinsfile`.

Stages, in order:

1. **init:** loads `utils.groovy` and reads the app version from `pom.xml` with `mvn help:evaluate`, dropping the `-SNAPSHOT` suffix (`1.1.0-SNAPSHOT` → `1.1.0`).
2. **Compile Application Code:** `mvn clean package` compiles, runs the tests and builds the Spring Boot JAR.
3. **Container build:**
   - Generates a `Containerfile` during the build. It uses a minimal Chainguard JRE base image, copies in the JAR, and labels the image with the Git commit (`org.opencontainers.image.commit`). The file is created fresh on every run and is listed in `.gitignore`, so it never goes stale against the JAR name.
   - Gets the AWS account ID from STS and builds the ECR registry address from it. Nothing account-specific is hardcoded.
   - Creates the ECR repository (an "already exists" error is ignored), logs Podman in to ECR with a token from `aws ecr get-login-password`, builds the image and pushes it.
   - Tags the image `<app-version>-jbn<build-number>` (for example `1.1.0-jbn42`), so every image in ECR traces back to the Jenkins build that produced it.
4. **Deploy to EKS:** stamps the chart's `appVersion` with `<app-version>-<build-number>`, writes a kubeconfig for the cluster into the workspace with `aws eks update-kubeconfig`, then runs `helm upgrade --install` and passes the new image with `--set image=...`.
5. **Version bump:** sets the next minor version in `pom.xml` (`1.1.0-SNAPSHOT` → `1.2.0-SNAPSHOT`) with `build-helper:parse-version` and `versions:set`. This runs only after a successful deployment, so a failed build never consumes a version number.
6. **Git update for version bump:** commits `pom.xml` as the CI identity and pushes it to `main`.

**Avoiding a build loop.** The bump commit pushed by the pipeline would normally trigger the pipeline again. Its message carries `[skip ci]`, and the job's Git SCM is set to *Polling ignores commits with certain messages* using the pattern `(?s).*\[skip ci\].*`, so polling skips the pipeline's own commits.

**Jenkins prerequisites:**

- On the agent: AWS CLI v2, Helm, Podman, Git
- Plugins: Pipeline, Git (provides the `gitUsernamePassword` binding, with a Git tool named `Default`), Credentials Binding
- Global tool configuration: a Maven installation named `Maven` (the `tools { maven 'Maven' }` block)

## AWS access model

The pipeline uses a single IAM user's access key. Getting it to work took two separate grants, because AWS IAM and Kubernetes authorization are separate systems:

1. **IAM policy:** lets the user use ECR and call `eks:DescribeCluster`, which `aws eks update-kubeconfig` needs to build a kubeconfig:

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Sid": "DescribeCluster_for_getting_cluster_config_and_full_ecr",
         "Effect": "Allow",
         "Action": [
           "ecr:*",
           "eks:DescribeCluster"
         ],
         "Resource": "*"
       }
     ]
   }
   ```

2. **EKS access entry:** with only the IAM policy, the user could fetch a kubeconfig, but every Helm call to the Kubernetes API was denied. Being able to *find* the cluster doesn't give rights *inside* it. The user had to be added to the cluster's **access entries** (type `Standard`) with an access policy that allows Helm to create the namespace and manage the release. The cluster creator gets this access automatically, which is why the problem only shows up when the pipeline uses a different identity.

## Deployment (Helm)

The chart in [`helm-chart/`](helm-chart/) is small on purpose:

- **Deployment:** one replica of the app container on port 8080. The image is not set in `values.yaml`; the pipeline passes it at deploy time.
- **Service:** `type: LoadBalancer`, port 8080. With no load balancer controller installed, EKS provisions an AWS load balancer for the Service and gives it a public DNS name.

The release is named `java-maven` and installed in the `java-maven` namespace (`--create-namespace`). `helm upgrade --install` makes the stage idempotent: the first run installs the release, and later runs upgrade it.

The kubeconfig is written to a file in the job workspace (`--kubeconfig test-cluster.config`) instead of `~/.kube/config`, so the pipeline doesn't depend on, or overwrite, the Jenkins user's own Kubernetes context.

## Infrastructure (eksctl)

[`eksctl/cluster.yaml`](eksctl/cluster.yaml) defines the test cluster:

- EKS 1.36 in `us-east-1`, one managed node group of 2 × `t3.small` with SSH using the `devops-key` key pair
- `disableDefaultAddons: true` with the add-ons listed explicitly: `eks-pod-identity-agent`, `vpc-cni`, `kube-proxy`, `coredns`
- **Pod Identity for the VPC CNI:** `AmazonEKS_CNI_Policy` is bound to the `aws-node` service account through a Pod Identity association, so the CNI's AWS permissions are scoped to that service account instead of relying on the node instance role
- **CoreDNS without a PodDisruptionBudget:** a lesson from tearing down earlier clusters (see [Troubleshooting](#troubleshooting)). Because default add-ons are disabled, `metrics-server` isn't installed either.

The cluster name `test-cluster` must match `EKS_CLUSTER_NAME` in the `Jenkinsfile`. The pipeline expects the cluster to exist already; it doesn't create it.

## Getting started

**Before the first run,** check the `environment` block of the `Jenkinsfile`: `AWS_REGION`, `EKS_CLUSTER_NAME`, `ECR_REPO_NAME`, `APP_NAMESPACE`, the credential IDs and the CI commit identity.

1. **Create the cluster** (an EC2 key pair named `devops-key` must exist in the region, or edit the `ssh` block):

   ```bash
   eksctl create cluster -f eksctl/cluster.yaml
   ```

2. **Create the pipeline's IAM user**, attach the policy from [AWS access model](#aws-access-model) and create an access key for it.

3. **Grant the user access to the cluster:**

   ```bash
   aws eks create-access-entry --cluster-name test-cluster \
     --principal-arn arn:aws:iam::<account-id>:user/<jenkins-user> --type STANDARD

   aws eks associate-access-policy --cluster-name test-cluster \
     --principal-arn arn:aws:iam::<account-id>:user/<jenkins-user> \
     --policy-arn arn:aws:eks::aws:cluster-access-policy/<access-policy> \
     --access-scope type=cluster
   ```

4. **Create the Jenkins credentials:**

   | Credential ID | Type | Purpose |
   |---|---|---|
   | `aws-jenkins-access-key` | Username with password: username = `AWS_ACCESS_KEY_ID`, password = `AWS_SECRET_ACCESS_KEY`, *Treat username as secret* checked | AWS CLI calls (STS, ECR, EKS) |
   | `git-pat-asgmt-11` | Username with password: GitHub username + Personal Access Token | Pushes the version-bump commit to GitHub |

5. **Create a Pipeline job** with *Pipeline script from SCM* pointing at this repo, enable *Poll SCM*, and add the *Polling ignores commits with certain messages* behaviour with `(?s).*\[skip ci\].*`.

6. **Run the job, then open the app:**

   ```bash
   aws eks update-kubeconfig --name test-cluster --region us-east-1
   kubectl get svc java-maven-app-svc -n java-maven
   # browse to http://<EXTERNAL-IP>:8080
   ```

**Teardown:** uninstall the release first so Kubernetes deletes the load balancer it created, then delete the cluster:

```bash
helm uninstall java-maven -n java-maven
eksctl delete cluster -f eksctl/cluster.yaml
```

## Troubleshooting

**`eksctl delete cluster` hangs forever on "N pods are unevictable from node ..."**

`eksctl` cordons every node in the node group up front, then drains them one at a time. On a small cluster (e.g. 2 nodes, one replica of `coredns`/`metrics-server` per node) this deadlocks against their `PodDisruptionBudget`s: evicting the replica on the node being drained is only allowed if the other replica is `Ready`, but that other replica can never reschedule because every node is already cordoned. The `PodDisruptionBudget` ends up reporting `ALLOWED DISRUPTIONS: 0`, and `eksctl` retries indefinitely.

Fix: since the cluster is being torn down anyway, delete the PDBs so eviction can proceed. The running `eksctl delete` picks this up on its next retry:

```bash
kubectl delete pdb coredns metrics-server -n kube-system
```

The current [`cluster.yaml`](eksctl/cluster.yaml) avoids the problem from the start: the CoreDNS PDB is disabled and `metrics-server` is not installed. Run `kubectl get pdb -A` to confirm no PDBs remain.

## Security notes

- AWS keys are stored as a Jenkins credential and only exposed inside `withCredentials` blocks. *Treat username as secret* masks the access key ID in build logs as well as the secret key.
- The GitHub push uses a Personal Access Token through the Git plugin's `gitUsernamePassword` binding, so the token is never written into the remote URL or the repo config.
- Shell tracing is turned off (`set +x`) around `podman login` so the ECR token isn't echoed into the console log.
- No registry credentials exist in the cluster. Nodes pull from ECR with their instance role.
- The app runs on a minimal Chainguard JRE base image.

## Known limitations / next steps

- **IAM scope:** `ecr:*` on `"*"` is far broader than the pipeline needs. Next step: list only the ECR actions used for login and push, and scope `eks:DescribeCluster` to the cluster ARN.
- **Long-lived access keys:** a production setup would replace the IAM user's static key with a role (e.g. an instance profile on the Jenkins host, or OIDC federation).
- **ECR token handling:** the token is held in a pipeline environment variable, which Jenkins doesn't mask, and passed to `podman login` with `-p`. `--password-stdin` would keep it off the command line.
- **`create-repository || true`** ignores every error, not just "repository already exists", so a real permissions failure only shows up later at push time.
- **Unpinned base image:** `cgr.dev/chainguard/jre:latest` can change between builds. Pinning a digest would make builds reproducible.
- **Single replica, no probes, no resource requests** in the chart. Fine for a demo, not for production.
- **No image scanning** before the push to ECR.

## Credits

- The demo Spring Boot application is based on the example app from the [TechWorld with Nana DevOps Bootcamp](https://www.techworld-with-nana.com/devops-bootcamp).
- The pipeline, Groovy helper script, Helm chart, eksctl cluster config and this documentation are my own work, built for the bootcamp's AWS EKS module.
