// Shared pipeline for Node.js projects that deploy to Vercel.
// Each project calls nodeVercelPipeline(...) from its own Jenkinsfile.
//
// Settings:
//   apps              (required) list of folders to build, each with:
//                       dir      folder name ('.' for the project root)
//                       install  install command (default: npm ci)
//                       checks   list of check commands (optional)
//                       test     test command (optional), run in its own Test stage
//                       build    build command (optional)
//   vercelProjectId   ID of the Jenkins credential holding the Vercel project ID.
//                     Leave it out and the project is checked but never deployed.
//   smokeUrls         addresses to open after a deploy (optional)
//   deployBranch      branch that goes live (default: main)
//   testReports       where test commands write JUnit XML reports
//                     (default: '**/test-results/*.xml'). Shown in Jenkins' Test Results tab.

def call(Map config) {
    pipeline {
        agent any

        tools {
            nodejs 'node22'
        }

        environment {
            CI = 'true'
            NEXT_TELEMETRY_DISABLED = '1'
        }

        options {
            timeout(time: 20, unit: 'MINUTES')
            disableConcurrentBuilds()
            buildDiscarder(logRotator(numToKeepStr: '10'))
        }

        stages {
            stage('Install') {
                steps {
                    script {
                        for (app in config.apps) {
                            dir(app.dir) {
                                sh(app.install ?: 'npm ci')
                            }
                        }
                    }
                }
            }

            stage('Check code') {
                steps {
                    script {
                        for (app in config.apps) {
                            dir(app.dir) {
                                for (command in (app.checks ?: [])) {
                                    sh(command)
                                }
                            }
                        }
                    }
                }
            }

            // Runs every push. A failing test stops the pipeline here, so nothing is deployed.
            stage('Test') {
                when {
                    // A plain loop rather than .any { }: Jenkins pipelines can't always run closures here
                    expression {
                        def hasTests = false
                        for (app in config.apps) {
                            if (app.test) {
                                hasTests = true
                            }
                        }
                        return hasTests
                    }
                }
                steps {
                    script {
                        for (app in config.apps) {
                            if (app.test) {
                                dir(app.dir) {
                                    sh(app.test)
                                }
                            }
                        }
                    }
                }
                post {
                    always {
                        script {
                            // Needs the JUnit plugin; skipped (not failed) if it isn't installed.
                            // skipPublishingChecks: don't try to post results to GitHub Checks (not set up here).
                            try {
                                def summary = junit(
                                    allowEmptyResults: true,
                                    skipPublishingChecks: true,
                                    testResults: config.testReports ?: '**/test-results/*.xml'
                                )
                                if (summary.totalCount > 0) {
                                    echo "Tests: ${summary.totalCount} run, ${summary.passCount} passed, ${summary.failCount} failed, ${summary.skipCount} skipped"
                                } else {
                                    echo 'Tests: no test report found. Does the test command write JUnit XML to test-results/?'
                                }
                            } catch (NoSuchMethodError ignored) {
                                echo 'JUnit plugin not installed: skipping the Test Results report.'
                            }
                        }
                    }
                }
            }

            stage('Build') {
                steps {
                    script {
                        for (app in config.apps) {
                            if (app.build) {
                                dir(app.dir) {
                                    sh(app.build)
                                }
                            }
                        }
                    }
                }
            }

            // Only runs if every stage above passed, and only for the live branch
            stage('Deploy') {
                when {
                    expression {
                        config.vercelProjectId && env.GIT_BRANCH == "origin/${config.deployBranch ?: 'main'}"
                    }
                }
                steps {
                    withCredentials([
                        string(credentialsId: 'vercel-token', variable: 'VERCEL_TOKEN'),
                        string(credentialsId: 'vercel-org-id', variable: 'VERCEL_ORG_ID'),
                        string(credentialsId: config.vercelProjectId, variable: 'VERCEL_PROJECT_ID')
                    ]) {
                        sh 'npx -y vercel@69.7.0 deploy --prod --yes'
                    }
                }
            }

            stage('Smoke test') {
                when {
                    expression {
                        config.vercelProjectId && config.smokeUrls && env.GIT_BRANCH == "origin/${config.deployBranch ?: 'main'}"
                    }
                }
                steps {
                    script {
                        for (url in config.smokeUrls) {
                            sh("curl -fsS --retry 5 --retry-delay 5 '${url}'")
                        }
                    }
                }
            }
        }

        post {
            success {
                echo "${env.JOB_NAME} passed every stage."
            }
            failure {
                echo "${env.JOB_NAME} failed: open the red stage and read its log."
            }
        }
    }
}