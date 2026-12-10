package com.branchradar.controller;

import com.branchradar.client.GitLabClient;
import com.branchradar.client.GitLabException;
import com.branchradar.config.GitLabProperties;
import com.branchradar.service.BranchService;
import com.branchradar.service.CommitGraphService;
import com.branchradar.service.CommitSearchService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 브랜치별 커밋 내역 화면. 조회 전용이며, 커밋 목록에 그래프 열을 붙여 보여 준다 ({@link CommitGraphService}).
 * q 가 있으면 메시지·작성자·SHA 로 검색한다 ({@link CommitSearchService}). 검색 결과는 중간 커밋이 빠져
 * 선을 이을 수 없으므로 그래프 열 없이 보여 준다.
 * count 는 그릴 커밋 수이고, "이전 커밋 더 보기" 가 늘려서 다시 요청한다.
 */
@Controller
public class CommitsController {

    private static final Pattern SHA = Pattern.compile("[0-9a-fA-F]{7,64}");

    private final BranchService branchService;
    private final CommitSearchService searchService;
    private final CommitGraphService graphService;
    private final GitLabClient client;
    private final GitLabProperties properties;

    public CommitsController(BranchService branchService, CommitSearchService searchService,
                             CommitGraphService graphService, GitLabClient client, GitLabProperties properties) {
        this.branchService = branchService;
        this.searchService = searchService;
        this.graphService = graphService;
        this.client = client;
        this.properties = properties;
    }

    /** branch 가 없으면 기준 브랜치, "*" 면 저장소 전체를 보여준다. */
    @GetMapping("/commits")
    public String commits(@RequestParam(required = false) String branch,
                          @RequestParam(required = false) String q,
                          @RequestParam(defaultValue = "0") int count,
                          Model model) {
        String name = branch == null || branch.isBlank() ? properties.branch().base() : branch.trim();
        String query = q == null ? "" : q.trim();
        model.addAttribute("branch", name);
        model.addAttribute("all", CommitSearchService.ALL_BRANCHES.equals(name));
        model.addAttribute("q", query);
        model.addAttribute("tokenConfigured", properties.gitlab().hasToken());
        try {
            GitLabClient.Project project = client.getProject();
            model.addAttribute("projectName", project.name());
            model.addAttribute("projectWebUrl", project.webUrl());
            model.addAttribute("branchNames", branchService.branchNames());
            if (query.isEmpty()) {
                model.addAttribute("graph", graphService.load(name, count));
            } else {
                model.addAttribute("search", searchService.search(name, query));
            }
        } catch (GitLabException e) {
            model.addAttribute("error", e.getMessage());
        }
        return "commits";
    }

    /**
     * 커밋을 포함하는 브랜치 (기준 브랜치가 맨 앞, 나머지는 이름순).
     * 커밋마다 GitLab 호출이 필요하므로 화면에 보이는 행만 app.js 가 나중에 조회한다.
     */
    @GetMapping("/api/commits/{sha}/branches")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> branches(@PathVariable String sha) {
        if (!SHA.matcher(sha).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "커밋 SHA 형식이 아닙니다."));
        }
        try {
            GitLabClient.Paged<GitLabClient.Ref> refs = client.commitBranches(sha);
            String base = properties.branch().base();
            List<String> names = refs.items().stream()
                    .map(GitLabClient.Ref::name)
                    .sorted(Comparator.comparing((String n) -> !n.equals(base)).thenComparing(Comparator.naturalOrder()))
                    .toList();
            return ResponseEntity.ok(Map.of("branches", names, "complete", refs.complete()));
        } catch (GitLabException e) {
            HttpStatus status = e.getStatus() == 404 ? HttpStatus.NOT_FOUND : HttpStatus.BAD_GATEWAY;
            return ResponseEntity.status(status).body(Map.of("error", e.getMessage()));
        }
    }
}
