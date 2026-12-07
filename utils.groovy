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
        env.AWS_ACCOUNT = sh(script:'aws sts get-caller-identity --query "Account" --output text', returnStdout: true).trim()
        env.ECR_REGISTRY = "${env.AWS_ACCOUNT}.dkr.ecr.${env.AWS_REGION}.amazonaws.com"
        
        echo "ECR Repo check"
        sh 'aws ecr create-repository --repository-name $ECR_REPO_NAME || true'

        echo "Logging in to the ECR"
        sh '''
            set +x 
            podman login -u AWS -p $ECR_TOKEN ${AWS_ACCOUNT}.dkr.ecr.${AWS_REGION}.amazonaws.com 
            set -x
            echo "Checking ECR login status"
            podman login ${AWS_ACCOUNT}.dkr.ecr.${AWS_REGION}.amazonaws.com 

        '''
        
        env.IMAGE_NAME = "${AWS_ACCOUNT}.dkr.ecr.${AWS_REGION}.amazonaws.com/${ECR_REPO_NAME}:${APP_VER}-jbn${BUILD_NUMBER}"
        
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
        sh "podman logout ${ECR_REGISTRY}"
}

void deployChartToEKS() {
    // Update Helm chart version
    sh "sed -i '/appVersion/c\\appVersion: $APP_VER-$BUILD_NUMBER' helm-chart/Chart.yaml"

    withCredentials([usernamePassword(credentialsId: env.AWS_JENKINS_CRED_ID, passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        // Get EKS cluster's config
        sh "aws eks update-kubeconfig --name ${EKS_CLUSTER_NAME} --region ${AWS_REGION} --kubeconfig ${EKS_CLUSTER_NAME}.config"
        // Install or Upgrade application on EKS
        sh "helm upgrade --install java-maven helm-chart --kubeconfig ${EKS_CLUSTER_NAME}.config -n ${APP_NAMESPACE} --create-namespace --set image=$IMAGE_NAME"
    }
}

void versionUpdate() {
    // If evertyhing went well so far it is time to new version.
    echo "Updating application version" // 
    sh '''mvn build-helper:parse-version versions:set -DnewVersion='${parsedVersion.majorVersion}.${parsedVersion.nextMinorVersion}.0-SNAPSHOT' -q versions:commit'''
}

void gitPushNewVersion() {
    withCredentials([gitUsernamePassword(credentialsId: GIT_CRED_ID, gitToolName: 'Default')]) {
        // gitUsernamePassword type of credential comes from "Git plugin"
        sh """
            git config --local user.name "${CI_USER_NAME}"
            git config --local user.email "${CI_USER_MAIL}"
            git add pom.xml
            git commit -m "Version bump ${SKIP_SIGN}"
            git push origin HEAD:main
        """
    }
}

void eksClusterCheck(){
    echo "Checking cluster existence"
    withCredentials([usernamePassword(credentialsId: env.AWS_JENKINS_CRED_ID, passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        try {
            sh("aws eks describe-cluster --name ${env.EKS_CLUSTER_NAME} --region ${env.AWS_REGION}")
        } catch (Exception e) {
            error("Cluster named '${env.EKS_CLUSTER_NAME}' not found ")
        }
    }
}


return this
