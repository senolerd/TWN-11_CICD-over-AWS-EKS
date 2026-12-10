def utils

pipeline {
    agent any
    options {
        disableConcurrentBuilds()
    }
    environment {
        //// CONTAINER SETTINGS ////
        // Application's base image for JRE. Image changes might need extra attention to CMD at utils.createContainerfile
        JRE                 = 'cgr.dev/chainguard/jre:latest'

        ////  PIPELINE  SETTINGS ////
        GIT_CRED_ID         = "git-pat-asgmt-11" // Username/Password type of credentials created with Git PAT
        CI_USER_NAME        = "Jenkins CI"
        CI_USER_MAIL        = "jenkins-ci@example.com"
        SKIP_SIGN           = "[skip ci]" // (?s).*\[skip ci\].*  for "Additional Behaviours/Polling ignores commits with certain messages"

        //// AWS SETTINGS ////
        // AWS_JENKINS_CRED_ID is a Username/Password type of Jenkins credential for CLI access works.
        // 
        // After creating access key for the IAM user, create the Jenkins credential this way; 
        // Use IAM's AWS_ACCESS_KEY_ID as username and IAM's AWS_SECRET_ACCESS_KEY as password. When creating 
        // the credential chose "Treat username as secret" for masking the KEY_ID at logging, too.
        // 
        // The pipeline will figure out the AWS account ID with AWS STS, then pulls kubeconfig file for Helm chart, 
        // create ECR registry and repo urls
        AWS_REGION          = 'us-east-1'
        AWS_JENKINS_CRED_ID = 'aws-jenkins-access-key'
        EKS_CLUSTER_NAME    = 'test-cluster' // The name that used at eksctl/cluster.yaml
        ECR_REPO_NAME       = 'java-maven-app'
        APP_NAMESPACE       = 'java-maven'
        LBC_CHART_VERSION   = '3.7.1' // Any version changes should reflect to eksctl/cluster.yaml
        PROJECT_HOST        = "www.senolerd.xyz"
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

                    echo "Deploy AWS LBC via Helm"
                    utils.deployLBCviaHelm()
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
                sh 'podman logout ${ECR_REGISTRY} || true'
            }
        }
    }
}
