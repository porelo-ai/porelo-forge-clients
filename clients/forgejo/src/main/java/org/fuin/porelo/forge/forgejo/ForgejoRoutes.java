package org.fuin.porelo.forge.forgejo;

import org.fuin.porelo.forge.http.Route;

/**
 * Every route this client asks, each as Forgejo's description names it, but {@link #PLAIN_KEYS} and
 * {@link #LOG_STORE}, which no description has.
 */
final class ForgejoRoutes {
    static final Route VERSION = route("GET", "/version");
    static final Route USER = route("GET", "/user");
    static final Route OWN_KEYS = route("GET", "/user/keys");
    static final Route ADD_KEY = route("POST", "/user/keys");
    static final Route DELETE_KEY = route("DELETE", "/user/keys/{id}");
    static final Route ORGANIZATIONS = route("GET", "/user/orgs");
    static final Route USER_REPOSITORIES = route("GET", "/user/repos");
    static final Route PROFILE = route("GET", "/users/{username}");
    static final Route USER_KEYS = route("GET", "/users/{username}/keys");
    static final Route ORGANIZATION_PERMISSIONS =
            route("GET", "/users/{username}/orgs/{org}/permissions");
    static final Route ORGANIZATION = route("GET", "/orgs/{org}");
    static final Route ORG_REPOSITORIES = route("GET", "/orgs/{org}/repos");
    static final Route CREATE_REPOSITORY = route("POST", "/orgs/{org}/repos");
    static final Route REPOSITORY = route("GET", "/repos/{owner}/{repo}");
    static final Route JOB_LOGS = route("GET", "/repos/{owner}/{repo}/actions/jobs/{job_id}/logs");
    static final Route RUNS = route("GET", "/repos/{owner}/{repo}/actions/runs");
    static final Route JOBS = route("GET", "/repos/{owner}/{repo}/actions/runs/{run_id}/jobs");
    static final Route BRANCH = route("GET", "/repos/{owner}/{repo}/branches/{branch}");
    static final Route PERMISSION =
            route("GET", "/repos/{owner}/{repo}/collaborators/{collaborator}/permission");
    static final Route COMMITS = route("GET", "/repos/{owner}/{repo}/commits");
    static final Route FORKS = route("GET", "/repos/{owner}/{repo}/forks");
    static final Route FORK = route("POST", "/repos/{owner}/{repo}/forks");
    static final Route HOOKS = route("GET", "/repos/{owner}/{repo}/hooks");
    static final Route CREATE_HOOK = route("POST", "/repos/{owner}/{repo}/hooks");
    static final Route EDIT_ISSUE_COMMENT =
            route("PATCH", "/repos/{owner}/{repo}/issues/comments/{id}");
    static final Route DELETE_ISSUE_COMMENT =
            route("DELETE", "/repos/{owner}/{repo}/issues/comments/{id}");
    static final Route ISSUE_COMMENTS =
            route("GET", "/repos/{owner}/{repo}/issues/{index}/comments");
    static final Route CREATE_ISSUE_COMMENT =
            route("POST", "/repos/{owner}/{repo}/issues/{index}/comments");
    static final Route DEPLOY_KEYS = route("GET", "/repos/{owner}/{repo}/keys");
    static final Route ADD_DEPLOY_KEY = route("POST", "/repos/{owner}/{repo}/keys");
    static final Route DELETE_DEPLOY_KEY = route("DELETE", "/repos/{owner}/{repo}/keys/{id}");
    static final Route LABELS = route("GET", "/repos/{owner}/{repo}/labels");
    static final Route CREATE_LABEL = route("POST", "/repos/{owner}/{repo}/labels");
    static final Route EDIT_LABEL = route("PATCH", "/repos/{owner}/{repo}/labels/{id}");
    static final Route DELETE_LABEL = route("DELETE", "/repos/{owner}/{repo}/labels/{id}");
    static final Route PULLS = route("GET", "/repos/{owner}/{repo}/pulls");
    static final Route CREATE_PULL = route("POST", "/repos/{owner}/{repo}/pulls");
    static final Route PULL_OF_BRANCHES = route("GET", "/repos/{owner}/{repo}/pulls/{base}/{head}");
    static final Route PULL = route("GET", "/repos/{owner}/{repo}/pulls/{index}");
    static final Route EDIT_PULL = route("PATCH", "/repos/{owner}/{repo}/pulls/{index}");
    static final Route PULL_COMMITS = route("GET", "/repos/{owner}/{repo}/pulls/{index}/commits");
    static final Route REVIEWS = route("GET", "/repos/{owner}/{repo}/pulls/{index}/reviews");
    static final Route CREATE_REVIEW = route("POST", "/repos/{owner}/{repo}/pulls/{index}/reviews");
    static final Route REVIEW_COMMENTS =
            route("GET", "/repos/{owner}/{repo}/pulls/{index}/reviews/{id}/comments");
    static final Route CREATE_REVIEW_COMMENT =
            route("POST", "/repos/{owner}/{repo}/pulls/{index}/reviews/{id}/comments");
    static final Route DELETE_REVIEW_COMMENT =
            route("DELETE", "/repos/{owner}/{repo}/pulls/{index}/reviews/{id}/comments/{comment}");
    static final Route DISMISS_REVIEW =
            route("POST", "/repos/{owner}/{repo}/pulls/{index}/reviews/{id}/dismissals");
    static final Route UNDISMISS_REVIEW =
            route("POST", "/repos/{owner}/{repo}/pulls/{index}/reviews/{id}/undismissals");
    static final Route STATUSES = route("GET", "/repos/{owner}/{repo}/statuses/{sha}");
    static final Route CREATE_STATUS = route("POST", "/repos/{owner}/{repo}/statuses/{sha}");

    /** The page of an account's keys at the web root, beside the API. */
    static final Route PLAIN_KEYS = route("GET", "/{username}.keys");

    /**
     * Where a job log's redirect leads outside the API. Its address may hold a signature, so the
     * whole of it is one parameter.
     */
    static final Route LOG_STORE = route("GET", "/{log}");

    private ForgejoRoutes() {}

    private static Route route(String method, String template) {
        return new Route("forgejo", method, template);
    }
}
