def utils

pipeline {
    agent any
    environment {
        //// CONTAINER SETTINGS ////
        // Application's base image for JRE. Image changes might need extra attention to CMD at utils.createContainerfile
        JRE                 = 'cgr.dev/chainguard/jre:latest'

        ////  PIPELINE  SETTINGS ////
        GIT_CRED_ID         = "git-pat-asgmt-11" // Username/Password type of credentials created with Git PAT
        CI_USER_NAME        = "Jenkins CI"
        CI_USER_MAIL        = "jenkins-ci@example.com"
        SKIP_SIGN           = "[skip ci]" // (?s).*\[skip ci\].*  for "Additional Behaviours"/"Polling ignores commits with certain messages"

        //// AWS SETTINGS ////
        // AWS_JENKINS_ACC_KEY_ID is a Username/Password type of Jenkins credential for CLI access works.
        // 
        // After creating access key for the IAM user, create the Jenkins credential this way; 
        // Use IAM's AWS_ACCESS_KEY_ID as username and IAM's AWS_SECRET_ACCESS_KEY as password. When creating 
        // the credential chose "Treat username as secret" for masking the KEY_ID at logging, too.
        // 
        // The pipeline will figure out the AWS account ID with AWS STS, then pulls kubeconfig file for Helm chart, 
        // create ECR registry and repo urls
        // ** Notice ***: 
        //      The user, whom AWS IAM access key going to be used, has to have some permission. Policy sample is 
        //      given on README.md. The user also should be added to "EKS Access Entries" as the type of "Standart" 
        //      if a deployment user is going to be different than who created the cluster.
        AWS_REGION          = 'us-east-1'
        AWS_JENKINS_CRED_ID = 'aws-jenkins-access-key'
        EKS_CLUSTER_NAME    = 'test-cluster' // The name that used at eksctl/cluster.yaml
        ECR_REPO_NAME       = 'java-maven-app'
        APP_NAMESPACE       = 'java-maven'
        LBC_CHART_VERSION   = '3.7.1' // Latest AWS EKS 1.37 compatible 
        LBC_SVC_ACC_NAME    = 'aws-load-balancer-controller'
        IAM_POLICY_NAME     = 'AWSLoadBalancerControllerIAMPolicy'
        IAM_ROLE_NAME       = 'AmazonEKSLoadBalancerControllerRole'
        // This DNS record will be created by ExternalDNS. Requires ACM cert for host. If test will be done via ALB IP (w/o TLS);
        // 1) Comment out "PROJECT_HOST" variable above
        // 2) Comment out "external-dns" item from eksctl/cluster.yaml addons
        // 3) Comment out "--set projectHost" from utils.deployAppChartToEKS() function
        // 4) Comment out "host" from helm-chart/templates/ingress.yaml at ingress rule
        PROJECT_HOST        = "www.senolerd.xyz"
        ACM_CERT_ARN        = "arn:aws:acm:us-east-1:823899318117:certificate/f44c21c2-e4c0-4917-9faf-e7159d91747d"
    }

    tools { 
        maven 'Maven'
    }

    stages {
        stage('init') {
            steps {
                script {
                    utils = load 'utils.groovy'
                    utils.__init__()
                    utils.eksClusterCheck()
                    env.APP_VER = utils.getAppVersion()
                }
            }
        }

        stage('Compile Application Code') {
            steps {
                script {
                    utils.buildCode()
                }
            }
        }

        stage('Container build') {
            steps{
                script{
                    echo "Creating OCI Containerfile for $APP_VER"
                    utils.createContainerfile()
                    utils.buildImage()
                    utils.pushToECR()
                }
            }
        }

        stage('Prepare EKS') {
            steps{
                script{
                    echo "Getting kubeconfig"
                    utils.getKubeconfig()

                    echo "Setup IAM & Pod Identity"
                    utils.setupIAMandPodIdentityForLBC()
                    
                    echo "Deploy AWS LBC via Helm"
                    utils.deployLBCviaHelm()

                    // echo "Verify AWS LBC Deployment"
                    // utils.verifyLBC()
                }
            }
        }

        stage("Deploy chart to EKS") {
            steps {
                script{
                    utils.deployAppChartToEKS()
                }
            }
        }

        stage("Version bump") {
            steps {
                script{
                    utils.versionUpdate()
                }
            }
        }

        stage("Git update for version bump") {
            steps {
                script {
                    utils.gitPushNewVersion()
                    // utils.verifyLBC()
                }
            }
        }
    }
    post {
        always {
            // Wipe the temporary directory even if the deployment fails
            script {
                def tmpDir = pwd(tmp: true)
                sh "rm -rf '${tmpDir}'/kubeconfig"
            }
        }
    }
}
