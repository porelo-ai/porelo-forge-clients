package org.fuin.porelo.forge.github;

import org.fuin.porelo.forge.http.Route;

/** The route of every request, each named after its operation in GitHub's OpenAPI description. */
final class GitHubRoutes {
    /** Where every GraphQL request goes; the description of the REST API does not name it. */
    static final Route GRAPHQL = route("POST", "/graphql");

    /** An account's key page, which lies beside the API and so in no description of it. */
    static final Route KEY_PAGE = route("GET", "/{username}.keys");

    /** Where a job log's redirect leads, an address of a store's own. */
    static final Route LOG_STORE = route("GET", "/{log}");

    /** Where a file is uploaded, beside the API; no description names it. */
    static final Route ATTACHMENT_UPLOAD = route("POST", "/user-attachments/assets");

    /** A file attached on GitHub's page, which lies beside the API. */
    static final Route ATTACHMENT_ON_PAGE = route("GET", "/user-attachments/files/{number}/{name}");

    /** Where an attachment's bytes lie, a signed address of a store's own. */
    static final Route ATTACHMENT_STORE = route("GET", "/{attachment}");

    static final Route ACTIONS_DOWNLOAD_JOB_LOGS_FOR_WORKFLOW_RUN =
            route("GET", "/repos/{owner}/{repo}/actions/jobs/{job_id}/logs");
    static final Route ACTIONS_LIST_JOBS_FOR_WORKFLOW_RUN =
            route("GET", "/repos/{owner}/{repo}/actions/runs/{run_id}/jobs");
    static final Route ACTIONS_LIST_WORKFLOW_RUNS_FOR_REPO =
            route("GET", "/repos/{owner}/{repo}/actions/runs");
    static final Route APPS_LIST_REPOS_ACCESSIBLE_TO_INSTALLATION =
            route("GET", "/installation/repositories");
    static final Route CHECKS_CREATE = route("POST", "/repos/{owner}/{repo}/check-runs");
    static final Route CHECKS_LIST_FOR_REF =
            route("GET", "/repos/{owner}/{repo}/commits/{ref}/check-runs");
    static final Route CHECKS_UPDATE =
            route("PATCH", "/repos/{owner}/{repo}/check-runs/{check_run_id}");
    static final Route GIT_GET_REF = route("GET", "/repos/{owner}/{repo}/git/ref/{ref}");
    static final Route ISSUES_ADD_BLOCKED_BY_DEPENDENCY =
            route("POST", "/repos/{owner}/{repo}/issues/{issue_number}/dependencies/blocked_by");
    static final Route ISSUES_ADD_SUB_ISSUE =
            route("POST", "/repos/{owner}/{repo}/issues/{issue_number}/sub_issues");
    static final Route ISSUES_CREATE = route("POST", "/repos/{owner}/{repo}/issues");
    static final Route ISSUES_CREATE_COMMENT =
            route("POST", "/repos/{owner}/{repo}/issues/{issue_number}/comments");
    static final Route ISSUES_CREATE_LABEL = route("POST", "/repos/{owner}/{repo}/labels");
    static final Route ISSUES_DELETE_COMMENT =
            route("DELETE", "/repos/{owner}/{repo}/issues/comments/{comment_id}");
    static final Route ISSUES_DELETE_LABEL = route("DELETE", "/repos/{owner}/{repo}/labels/{name}");
    static final Route ISSUES_GET = route("GET", "/repos/{owner}/{repo}/issues/{issue_number}");
    static final Route ISSUES_GET_PARENT =
            route("GET", "/repos/{owner}/{repo}/issues/{issue_number}/parent");
    static final Route ISSUES_LIST_COMMENTS =
            route("GET", "/repos/{owner}/{repo}/issues/{issue_number}/comments");
    static final Route ISSUES_LIST_DEPENDENCIES_BLOCKED_BY =
            route("GET", "/repos/{owner}/{repo}/issues/{issue_number}/dependencies/blocked_by");
    static final Route ISSUES_LIST_DEPENDENCIES_BLOCKING =
            route("GET", "/repos/{owner}/{repo}/issues/{issue_number}/dependencies/blocking");
    static final Route ISSUES_LIST_FOR_REPO = route("GET", "/repos/{owner}/{repo}/issues");
    static final Route ISSUES_LIST_LABELS_FOR_REPO = route("GET", "/repos/{owner}/{repo}/labels");
    static final Route ISSUES_LIST_SUB_ISSUES =
            route("GET", "/repos/{owner}/{repo}/issues/{issue_number}/sub_issues");
    static final Route ISSUES_REMOVE_DEPENDENCY_BLOCKED_BY =
            route(
                    "DELETE",
                    "/repos/{owner}/{repo}/issues/{issue_number}/dependencies/blocked_by/{issue_id}");
    static final Route ISSUES_REMOVE_SUB_ISSUE =
            route("DELETE", "/repos/{owner}/{repo}/issues/{issue_number}/sub_issue");
    static final Route ISSUES_REPRIORITIZE_SUB_ISSUE =
            route("PATCH", "/repos/{owner}/{repo}/issues/{issue_number}/sub_issues/priority");
    static final Route ISSUES_UPDATE =
            route("PATCH", "/repos/{owner}/{repo}/issues/{issue_number}");
    static final Route ISSUES_UPDATE_COMMENT =
            route("PATCH", "/repos/{owner}/{repo}/issues/comments/{comment_id}");
    static final Route ISSUES_UPDATE_LABEL = route("PATCH", "/repos/{owner}/{repo}/labels/{name}");
    static final Route META_GET = route("GET", "/meta");
    static final Route ORGS_GET_MEMBERSHIP_FOR_AUTHENTICATED_USER =
            route("GET", "/user/memberships/orgs/{org}");
    static final Route ORGS_GET_MEMBERSHIP_FOR_USER =
            route("GET", "/orgs/{org}/memberships/{username}");
    static final Route ORGS_LIST_ISSUE_FIELDS = route("GET", "/orgs/{org}/issue-fields");
    static final Route PROJECTS_LIST_ITEMS_FOR_ORG =
            route("GET", "/orgs/{org}/projectsV2/{project_number}/items");
    static final Route PULLS_CREATE = route("POST", "/repos/{owner}/{repo}/pulls");
    static final Route PULLS_CREATE_REPLY_FOR_REVIEW_COMMENT =
            route(
                    "POST",
                    "/repos/{owner}/{repo}/pulls/{pull_number}/comments/{comment_id}/replies");
    static final Route PULLS_CREATE_REVIEW =
            route("POST", "/repos/{owner}/{repo}/pulls/{pull_number}/reviews");
    static final Route PULLS_CREATE_REVIEW_COMMENT =
            route("POST", "/repos/{owner}/{repo}/pulls/{pull_number}/comments");
    static final Route PULLS_DELETE_REVIEW_COMMENT =
            route("DELETE", "/repos/{owner}/{repo}/pulls/comments/{comment_id}");
    static final Route PULLS_GET = route("GET", "/repos/{owner}/{repo}/pulls/{pull_number}");
    static final Route PULLS_LIST = route("GET", "/repos/{owner}/{repo}/pulls");
    static final Route PULLS_LIST_COMMENTS_FOR_REVIEW =
            route("GET", "/repos/{owner}/{repo}/pulls/{pull_number}/reviews/{review_id}/comments");
    static final Route PULLS_LIST_COMMITS =
            route("GET", "/repos/{owner}/{repo}/pulls/{pull_number}/commits");
    static final Route PULLS_LIST_REVIEWS =
            route("GET", "/repos/{owner}/{repo}/pulls/{pull_number}/reviews");
    static final Route PULLS_LIST_REVIEW_COMMENTS =
            route("GET", "/repos/{owner}/{repo}/pulls/{pull_number}/comments");
    static final Route PULLS_UPDATE = route("PATCH", "/repos/{owner}/{repo}/pulls/{pull_number}");
    static final Route PULLS_UPDATE_REVIEW_COMMENT =
            route("PATCH", "/repos/{owner}/{repo}/pulls/comments/{comment_id}");
    static final Route REPOS_COMPARE_COMMITS =
            route("GET", "/repos/{owner}/{repo}/compare/{basehead}");
    static final Route REPOS_CREATE_DEPLOY_KEY = route("POST", "/repos/{owner}/{repo}/keys");
    static final Route REPOS_CREATE_FORK = route("POST", "/repos/{owner}/{repo}/forks");
    static final Route REPOS_CREATE_IN_ORG = route("POST", "/orgs/{org}/repos");
    static final Route REPOS_DELETE_DEPLOY_KEY =
            route("DELETE", "/repos/{owner}/{repo}/keys/{key_id}");
    static final Route REPOS_GET = route("GET", "/repos/{owner}/{repo}");
    static final Route REPOS_GET_COLLABORATOR_PERMISSION_LEVEL =
            route("GET", "/repos/{owner}/{repo}/collaborators/{username}/permission");
    static final Route REPOS_GET_COMBINED_STATUS_FOR_REF =
            route("GET", "/repos/{owner}/{repo}/commits/{ref}/status");
    static final Route REPOS_LIST_COMMITS = route("GET", "/repos/{owner}/{repo}/commits");
    static final Route REPOS_LIST_DEPLOY_KEYS = route("GET", "/repos/{owner}/{repo}/keys");
    static final Route REPOS_LIST_FORKS = route("GET", "/repos/{owner}/{repo}/forks");
    static final Route REPOS_LIST_FOR_AUTHENTICATED_USER = route("GET", "/user/repos");
    static final Route USERS_CREATE_PUBLIC_SSH_KEY_FOR_AUTHENTICATED_USER =
            route("POST", "/user/keys");
    static final Route USERS_CREATE_SSH_SIGNING_KEY_FOR_AUTHENTICATED_USER =
            route("POST", "/user/ssh_signing_keys");
    static final Route USERS_DELETE_PUBLIC_SSH_KEY_FOR_AUTHENTICATED_USER =
            route("DELETE", "/user/keys/{key_id}");
    static final Route USERS_DELETE_SSH_SIGNING_KEY_FOR_AUTHENTICATED_USER =
            route("DELETE", "/user/ssh_signing_keys/{ssh_signing_key_id}");
    static final Route USERS_GET_AUTHENTICATED = route("GET", "/user");
    static final Route USERS_GET_BY_USERNAME = route("GET", "/users/{username}");
    static final Route USERS_LIST_PUBLIC_KEYS_FOR_USER = route("GET", "/users/{username}/keys");
    static final Route USERS_LIST_PUBLIC_SSH_KEYS_FOR_AUTHENTICATED_USER =
            route("GET", "/user/keys");
    static final Route USERS_LIST_SSH_SIGNING_KEYS_FOR_AUTHENTICATED_USER =
            route("GET", "/user/ssh_signing_keys");
    static final Route USERS_LIST_SSH_SIGNING_KEYS_FOR_USER =
            route("GET", "/users/{username}/ssh_signing_keys");

    private GitHubRoutes() {}

    private static Route route(String method, String template) {
        return new Route("github", method, template);
    }
}
