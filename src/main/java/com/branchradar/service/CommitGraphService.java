package com.branchradar.service;

import com.branchradar.client.GitLabClient;
import com.branchradar.client.GitLabException;
import com.branchradar.config.GitLabProperties;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 커밋 그래프(소스트리의 Graph 열). 최근 커밋 N개를 읽어 부모 관계(parent_ids)로 세로줄(레인)을 배치한다.
 * <p>
 * - GitLab 이 주는 순서(날짜순, 버전에 따라 페이지 안에서 뒤집힘)를 믿지 않고, 읽은 범위 안에서
 *   "자식이 부모보다 먼저" 오도록 직접 정렬한다 (git log --date-order 와 같은 방식).
 * - 읽은 범위 밖의 부모로 가는 선은 맨 아래까지 이어서 그린다 (이력이 더 있다는 뜻).
 * - 브랜치·태그 라벨은 브랜치 목록과 태그 목록에 들어 있는 커밋 SHA 로 붙인다 (커밋마다 호출하지 않음).
 */
@Service
public class CommitGraphService {

    /** 한 번에 더 읽는 커밋 수 */
    public static final int STEP = 300;
    /** 화면에 그리는 최대 커밋 수 */
    public static final int MAX_COMMITS = 2000;
    private static final int PAGE_SIZE = 100;

    /** 한 행의 높이와 레인 간격(px). 템플릿의 svg 와 css(.graph-table) 가 같은 값을 쓴다 */
    static final int ROW_H = 40;
    static final int LANE_W = 14;
    static final int PAD = 10;
    private static final int COLORS = 8;

    private final CommitSearchService commits;
    private final GitLabClient client;
    private final GitLabProperties properties;

    public CommitGraphService(CommitSearchService commits, GitLabClient client, GitLabProperties properties) {
        this.commits = commits;
        this.client = client;
        this.properties = properties;
    }

    public enum Kind { PASS, IN, OUT }

    /**
     * 행 하나 안의 선 한 개.
     * PASS: 이 커밋과 상관없이 지나가는 세로줄 / IN: 위(자식)에서 이 커밋으로 / OUT: 이 커밋에서 아래(부모)로
     */
    public record Edge(int from, int to, Kind kind) {

        /** 선 색은 레인 번호로 정한다. 다른 레인으로 꺾이는 선은 "커밋 쪽이 아닌" 레인의 색 */
        public int color() {
            return (kind == Kind.OUT ? to : from) % COLORS;
        }

        /** svg path. 행의 위(y=0) → 커밋 점(가운데) → 아래(y=ROW_H) */
        public String path() {
            int x1 = laneX(from);
            int x2 = laneX(to);
            int mid = ROW_H / 2;
            return switch (kind) {
                case PASS -> "M" + x1 + " 0V" + ROW_H;
                case IN -> from == to ? "M" + x1 + " 0V" + mid : curve(x1, 0, x2, mid);
                case OUT -> from == to ? "M" + x1 + " " + mid + "V" + ROW_H : curve(x1, mid, x2, ROW_H);
            };
        }

        private static String curve(int x1, int y1, int x2, int y2) {
            int bend = (y2 - y1) * 2 / 3;
            return "M" + x1 + " " + y1 + "C" + x1 + " " + (y1 + bend) + " " + x2 + " " + (y2 - bend) + " " + x2 + " " + y2;
        }
    }

    public record Row(GitLabClient.Commit commit, int lane, List<Edge> edges, List<String> branches, List<String> tags) {

        public int x() {
            return laneX(lane);
        }

        public int color() {
            return lane % COLORS;
        }

        public boolean merge() {
            return commit.parentIds() != null && commit.parentIds().size() > 1;
        }
    }

    /**
     * @param lanes     가장 넓은 곳의 레인 수
     * @param hasMore   더 오래된 커밋을 이어서 읽을 수 있는지
     * @param nextCount "더 보기" 가 요청할 커밋 수
     * @param limited   true 면 상한(MAX_COMMITS 또는 max-pages)에 닿아 더 읽지 않는다
     */
    public record Graph(List<Row> rows, int lanes, boolean hasMore, int nextCount, boolean limited) {

        public int width() {
            return PAD * 2 + Math.max(0, lanes - 1) * LANE_W;
        }

        public int rowHeight() {
            return ROW_H;
        }
    }

    static int laneX(int lane) {
        return PAD + lane * LANE_W;
    }

    /** branch 가 {@link CommitSearchService#ALL_BRANCHES} 면 저장소 전체. count 는 STEP 단위로 맞춘다. */
    public Graph load(String branch, int count) {
        int limit = Math.min(MAX_COMMITS, Math.max(STEP, (count + STEP - 1) / STEP * STEP));
        int maxPages = Math.max(1, properties.gitlab().maxPages());

        Map<String, GitLabClient.Commit> byId = new LinkedHashMap<>();   // all=true 는 페이지 사이에 겹칠 수 있어 SHA 로 거른다
        boolean more = true;
        int page = 1;
        for (; more && byId.size() < limit && page <= maxPages; page++) {
            GitLabClient.CommitPage res = commits.list(branch, page, PAGE_SIZE);
            for (GitLabClient.Commit c : res.items()) {
                if (c.id() != null) byId.putIfAbsent(c.id(), c);
            }
            more = res.hasNext();
        }
        List<GitLabClient.Commit> loaded = new ArrayList<>(byId.values());
        if (loaded.size() > limit) loaded = loaded.subList(0, limit);

        boolean canGrow = limit < MAX_COMMITS && page <= maxPages;
        List<Row> rows = layout(loaded, branchLabels(), tagLabels());
        int lanes = rows.stream().flatMap(r -> r.edges().stream())
                .mapToInt(e -> Math.max(e.from(), e.to()) + 1).max().orElse(1);
        lanes = Math.max(lanes, rows.stream().mapToInt(r -> r.lane() + 1).max().orElse(1));
        return new Graph(rows, lanes, more && canGrow, limit + STEP, more && !canGrow);
    }

    /** 커밋 SHA → 그 커밋을 가리키는 브랜치 (기준 브랜치가 맨 앞, 나머지는 이름순) */
    private Map<String, List<String>> branchLabels() {
        String base = properties.branch().base();
        Map<String, List<String>> labels = new HashMap<>();
        client.listBranches().items().stream()
                .filter(b -> b.commit() != null && b.commit().id() != null)
                .sorted(Comparator.comparing((GitLabClient.Branch b) -> !b.name().equals(base))
                        .thenComparing(GitLabClient.Branch::name))
                .forEach(b -> labels.computeIfAbsent(b.commit().id(), k -> new ArrayList<>()).add(b.name()));
        return labels;
    }

    /** 커밋 SHA → 태그. 태그 조회가 꺼져 있거나 실패하면 라벨 없이 그린다 (그래프는 계속 보여 준다) */
    private Map<String, List<String>> tagLabels() {
        Map<String, List<String>> labels = new HashMap<>();
        if (!properties.tag().enabled()) return labels;
        try {
            for (GitLabClient.Tag t : client.listTags().items()) {
                if (t.commit() != null && t.commit().id() != null) {
                    labels.computeIfAbsent(t.commit().id(), k -> new ArrayList<>()).add(t.name());
                }
            }
        } catch (GitLabException e) {
            labels.clear();
        }
        return labels;
    }

    // ---------------------------------------------------------------- 배치

    static List<Row> layout(List<GitLabClient.Commit> commits,
                            Map<String, List<String>> branches, Map<String, List<String>> tags) {
        List<Row> rows = new ArrayList<>();
        List<String> lanes = new ArrayList<>();   // 레인마다 "다음에 올 커밋 SHA". null 이면 빈 레인

        for (GitLabClient.Commit c : childrenFirst(commits)) {
            List<Edge> edges = new ArrayList<>();

            // 1) 위에서 이 커밋을 기다리던 레인 (자식이 여럿이면 여러 개 → 여기서 하나로 모인다)
            List<Integer> incoming = new ArrayList<>();
            for (int i = 0; i < lanes.size(); i++) {
                if (c.id().equals(lanes.get(i))) incoming.add(i);
            }
            int lane = incoming.isEmpty() ? freeLane(lanes) : incoming.get(0);
            for (int i : incoming) {
                edges.add(new Edge(i, lane, Kind.IN));
                lanes.set(i, null);
            }

            // 2) 이 커밋과 상관없이 지나가는 레인
            for (int i = 0; i < lanes.size(); i++) {
                if (lanes.get(i) != null) edges.add(new Edge(i, i, Kind.PASS));
            }

            // 3) 부모로 내려가는 선. 첫 번째 부모는 같은 레인을 이어 쓰고, 이미 다른 레인이 기다리는 부모면 그 레인으로 합친다
            Set<String> parents = new LinkedHashSet<>(c.parentIds() == null ? List.of() : c.parentIds());
            boolean first = true;
            for (String p : parents) {
                int target = lanes.indexOf(p);
                if (target < 0) {
                    target = first && lanes.get(lane) == null ? lane : freeLane(lanes);
                    lanes.set(target, p);
                }
                edges.add(new Edge(lane, target, Kind.OUT));
                first = false;
            }

            while (!lanes.isEmpty() && lanes.get(lanes.size() - 1) == null) lanes.remove(lanes.size() - 1);
            rows.add(new Row(c, lane, List.copyOf(edges),
                    branches.getOrDefault(c.id(), List.of()), tags.getOrDefault(c.id(), List.of())));
        }
        return rows;
    }

    /** 가장 왼쪽의 빈 레인 번호. 없으면 새 레인을 만든다 */
    private static int freeLane(List<String> lanes) {
        int i = lanes.indexOf(null);
        if (i >= 0) return i;
        lanes.add(null);
        return lanes.size() - 1;
    }

    /**
     * 받은 순서(최신순)를 최대한 지키면서, 목록 안에 있는 자식이 모두 나온 뒤에 부모가 나오도록 정렬한다.
     * 커밋 날짜가 뒤바뀐 이력(시계가 틀린 PC, rebase)에서도 선이 위로 거슬러 올라가지 않는다.
     */
    static List<GitLabClient.Commit> childrenFirst(List<GitLabClient.Commit> commits) {
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < commits.size(); i++) index.putIfAbsent(commits.get(i).id(), i);

        int[] waiting = new int[commits.size()];   // 아직 나오지 않은 자식 수
        List<Set<Integer>> parentsOf = new ArrayList<>();
        for (int i = 0; i < commits.size(); i++) {
            Set<Integer> ps = new LinkedHashSet<>();
            List<String> ids = commits.get(i).parentIds();
            if (ids != null && index.get(commits.get(i).id()) == i) {
                for (String p : ids) {
                    Integer pi = index.get(p);
                    if (pi != null && pi != i && ps.add(pi)) waiting[pi]++;
                }
            }
            parentsOf.add(ps);
        }

        PriorityQueue<Integer> ready = new PriorityQueue<>();
        for (int i = 0; i < commits.size(); i++) {
            if (waiting[i] == 0 && index.get(commits.get(i).id()) == i) ready.add(i);
        }
        List<GitLabClient.Commit> sorted = new ArrayList<>(commits.size());
        while (!ready.isEmpty()) {
            int i = ready.poll();
            sorted.add(commits.get(i));
            for (int p : parentsOf.get(i)) {
                if (--waiting[p] == 0) ready.add(p);
            }
        }
        return sorted;
    }
}
