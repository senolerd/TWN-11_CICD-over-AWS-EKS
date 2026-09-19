## Java Maven application CI/CD with Jenkins and AWS EKS/ECR

A Spring Boot (Java/Maven) app deployed to AWS EKS via a Jenkins pipeline, using ECR as the image registry and Helm for the release.

### Repository layout

- `src/`, `pom.xml` — the Java Maven application
- `Jenkinsfile` — main pipeline: builds the app, pushes to ECR, deploys to AWS EKS
- `Jenkinsfile-local-kvm` — alternate pipeline for non-AWS clusters (bare-metal/KVM/local k8s), pushing to Docker Hub instead of ECR
- `utils.groovy` — shared pipeline steps used by both Jenkinsfiles
- `helm-chart/` — Helm chart used to deploy the app
- `eksctl/cluster.yaml` — eksctl config for provisioning the test EKS cluster used by the `Jenkinsfile` pipeline

<br>

### Required tooling on the Jenkins agent

- `awscli2` — pulls the EKS cluster kubeconfig, authenticates to ECR
- `helm` — installs/upgrades the application release
- `maven` — builds the app

<br>

### Jenkins credentials required (`Jenkinsfile`)

| Credential ID | Type | Purpose |
|---|---|---|
| `aws-jenkins-access-key` | Username/Password (username treated as secret) | `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` for AWS CLI calls |
| `git_rsa_priv` | SSH key | Pushes the version-bump commit back to GitHub |

`Jenkinsfile-local-kvm` additionally needs `dockerhub-pat-rw` (registry push) and `k8s-config-kvm` (kubeconfig file credential).

<br>

### Pipeline workflow (`Jenkinsfile`)

- Pulls the Java Maven app from GitHub
- Compiles the app code
- Creates an OCI image, tags it for ECR and pushes it
  - Gets an ECR login token via AWS CLI
  - Gets the AWS account ID via AWS STS
  - Builds the registry address from the account ID and logs in
  - Creates the ECR repo if it doesn't exist yet
  - Builds the image tagged with app version + Jenkins build number
  - Pushes the image
- Deploys (creates/upgrades) the Helm release on AWS EKS
- Bumps the app version in `pom.xml` for the next minor release
- Pushes the version-bumped `pom.xml` back to the repo

<br>

*Ingress activity (Gateway Class, Gateway and HTTPRoute) is not included to heither to pipeline nor helm chart on purpose.*

*There is another jenkins file "Jenkinsfile-local-kvm" if it would like to be run against to LKE, baremetal, kvm kind of k8s clusters* 


<br>

Quick Policy for the user going to be used their Access Key for deployment pipeline:
```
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

<br>

### Troubleshooting

**`eksctl delete cluster` hangs forever on "N pods are unevictable from node ..."**

`eksctl` cordons every node in the nodegroup up front, then drains them one at a time. On a small cluster (e.g. 2 nodes, one replica of `coredns`/`metrics-server` per node) this deadlocks against their `PodDisruptionBudget`s: eviction of the replica on the node being drained is only allowed if the other replica is `Ready`, but that other replica can never reschedule since every node is already cordoned. The `PodDisruptionBudget` ends up reporting `ALLOWED DISRUPTIONS: 0` and `eksctl` retries indefinitely.

Fix — since the cluster is being torn down anyway, drop the PDBs so eviction can proceed; the in-progress `eksctl delete` will pick this up on its next retry:
```
kubectl delete pdb coredns metrics-server -n kube-system
```