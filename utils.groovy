void __init__(){
    // Create temporary file that will be removed after every build
    def tmpDir = pwd(tmp: true)
    env.KUBECONFIG = "${tmpDir}/kubeconfig"

    withCredentials([usernamePassword(credentialsId: env.AWS_JENKINS_CRED_ID, passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        env.AWS_ACCOUNT_ID = sh(script:'aws sts get-caller-identity --query "Account" --output text', returnStdout: true).trim()
    }
}

String getAppVersion() {
    echo 'Getting current version from pom.xml'
    return sh(script:'mvn help:evaluate -Dexpression=project.version -q -DforceStdout', returnStdout: true).trim().split('-')[0]
    }

void buildCode() {
    echo 'Building application code to JAR'
    sh 'mvn clean package'
    }

void createContainerfile() {
    env.JAR_FILE = sh(script: 'ls target/*.jar', returnStdout: true).trim().split('/')[1]

    sh """
    cat << EOF > Containerfile
FROM $JRE
LABEL org.opencontainers.image.commit="$GIT_COMMIT"
EXPOSE 8080
WORKDIR /app
COPY target/$JAR_FILE .
CMD ["-jar", "$JAR_FILE"]
EOF
    """
}

void buildImage() {
    withCredentials([usernamePassword(credentialsId: env.AWS_JENKINS_CRED_ID, passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        env.ECR_TOKEN = sh(script:'aws ecr get-login-password', returnStdout: true).trim()
        env.ECR_REGISTRY = "${env.AWS_ACCOUNT_ID}.dkr.ecr.${env.AWS_REGION}.amazonaws.com"
        
        echo "ECR Repo check"
        sh 'aws ecr create-repository --repository-name $ECR_REPO_NAME || true'

        echo "Logging in to the ECR"
        sh '''
            set +x 
            podman login -u AWS -p $ECR_TOKEN ${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com 
            set -x
            echo "Checking ECR login status"
            podman login ${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com 

        '''
        
        env.IMAGE_NAME = "${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com/${ECR_REPO_NAME}:${APP_VER}-jbn${BUILD_NUMBER}"
        
        echo "Building image"
        sh """
            podman build -t ${env.IMAGE_NAME} .
            podman image prune -f
        """
        }
    }

void pushToECR(){
        echo "Pushing image to ${env.ECR_REGISTRY}"
        sh "podman push ${env.IMAGE_NAME}"
        sh "podman image rm ${env.IMAGE_NAME}"
        sh "podman logout ${ECR_REGISTRY}"
}

void getKubeconfig(){
    withCredentials([usernamePassword(credentialsId: env.AWS_JENKINS_CRED_ID, passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        sh "aws eks update-kubeconfig --name ${EKS_CLUSTER_NAME} --region ${AWS_REGION} --kubeconfig ${KUBECONFIG}"
    }
 }

void setupIAMandPodIdentityForLBC(){
    withCredentials([usernamePassword(credentialsId: env.AWS_JENKINS_CRED_ID, passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {

        sh ''' 
            # set -e
            # Download and create IAM Policy for LBC
            curl -sSL -o iam_policy.json https://raw.githubusercontent.com/kubernetes-sigs/aws-load-balancer-controller/v3.6.3/docs/install/iam_policy.json
            
            echo "Creating policy"
            if ! aws iam get-policy --policy-arn  arn:aws:iam::${ACCOUNT_ID}:policy/${IAM_POLICY_NAME} >/dev/null 2>&1; then
                aws iam create-policy \
                --policy-name ${IAM_POLICY_NAME} \
                --policy-document file://iam_policy.json || true
            fi


            cat <<EOF > trust-policy.json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Principal": {
        "Service": "pods.eks.amazonaws.com"
      },
      "Action": [
        "sts:AssumeRole",
        "sts:TagSession"
      ]
    }
  ]
}
EOF

            echo "Create IAM Role with Pod Identity Trust Policy"            
            if ! aws iam get-role --role-name ${IAM_ROLE_NAME} >/dev/null 2>&1; then
                aws iam create-role \
                --role-name ${IAM_ROLE_NAME} \
                --assume-role-policy-document file://trust-policy.json
            else
                aws iam update-assume-role-policy \
                --role-name ${IAM_ROLE_NAME} \
                --policy-document file://trust-policy.json
            fi

            aws iam attach-role-policy \
            --role-name ${IAM_ROLE_NAME} \
            --policy-arn arn:aws:iam::${AWS_ACCOUNT_ID}:policy/${IAM_POLICY_NAME}

            # Create Pod Identity Association if it does not exist
            EXISTING_ASSOC=$(aws eks list-pod-identity-associations \
            --cluster-name ${EKS_CLUSTER_NAME} \
            --namespace kube-system \
            --service-account ${LBC_SVC_ACC_NAME} \
            --region ${AWS_REGION} \
            --query 'associations[0].associationId' \
            --output text)

            if [ "$EXISTING_ASSOC" = "None" ] || [ -z "$EXISTING_ASSOC" ]; then
                aws eks create-pod-identity-association \
                    --cluster-name ${EKS_CLUSTER_NAME} \
                    --namespace kube-system \
                    --service-account ${LBC_SVC_ACC_NAME} \
                    --role-arn arn:aws:iam::${AWS_ACCOUNT_ID}:role/${IAM_ROLE_NAME} \
                    --region ${AWS_REGION}
                echo "Pod Identity association created"
            else
                echo "Pod Identity association already exists: $EXISTING_ASSOC"
            fi
        '''
    }
 }

void deployLBCviaHelm(){
    withCredentials([usernamePassword(credentialsId: env.AWS_JENKINS_CRED_ID, passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        env.VPC_ID = sh(script: """ 
                        aws eks describe-cluster \
                            --name ${env.EKS_CLUSTER_NAME} \
                            --region ${env.AWS_REGION} \
                            --query "cluster.resourcesVpcConfig.vpcId" \
                            --output text
                        """, returnStdout: true ).trim()

        sh ''' 
            set -e
            helm repo add eks https://aws.github.io/eks-charts
            helm repo update eks

            helm upgrade --install aws-load-balancer-controller eks/aws-load-balancer-controller \
                -n kube-system \
                --set clusterName=${EKS_CLUSTER_NAME} \
                --set serviceAccount.create=true \
                --set serviceAccount.name=${LBC_SVC_ACC_NAME} \
                --set region=${AWS_REGION} \
                --set vpcId=${VPC_ID} \
                --set keepTLSSecret=true \
                --version ${LBC_CHART_VERSION} \
                --wait        
        ''' 
    }
}

void deployAppChartToEKS() {
    // Update Helm chart version
    sh "sed -i '/appVersion/c\\appVersion: $APP_VER-$BUILD_NUMBER' helm-chart/Chart.yaml"
    withCredentials([usernamePassword(credentialsId: env.AWS_JENKINS_CRED_ID, passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        // Install/Upgrade java-maven on EKS
        sh """
        helm upgrade --install java-maven helm-chart \
        -n ${APP_NAMESPACE} --create-namespace \
        --set image=$IMAGE_NAME \
        --set projectHost=$PROJECT_HOST \

        """
    }
}
        // --set acmCertArn=$ACM_CERT_ARN \
void versionUpdate() {
    // If evertyhing went well so far it is time to new version.
    echo "Updating application version" // 
    sh '''mvn build-helper:parse-version versions:set -DnewVersion='${parsedVersion.majorVersion}.${parsedVersion.nextMinorVersion}.0-SNAPSHOT' -q versions:commit'''
}

void gitPushNewVersion() {
    withCredentials([gitUsernamePassword(credentialsId: GIT_CRED_ID, gitToolName: 'Default')]) {
        sh """
            git config --local user.name "${CI_USER_NAME}"
            git config --local user.email "${CI_USER_MAIL}"
            git add pom.xml
            git commit -m "Version bump ${SKIP_SIGN}"
            git push origin HEAD:${GIT_BRANCH.split('/')[1]}
        """
    }
}

void eksClusterCheck(){
    echo "Checking cluster existence"
    withCredentials([usernamePassword(credentialsId: env.AWS_JENKINS_CRED_ID, passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        try {
            sh("aws eks describe-cluster --name ${env.EKS_CLUSTER_NAME} --region ${env.AWS_REGION} > /dev/null") 
        } catch (Exception e) {
            error("Cluster named '${env.EKS_CLUSTER_NAME}' not found ")
        }
    }
}

return this
