package build;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.maven.execution.BuildSuccess;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.ProjectDependencyGraph;
import org.apache.maven.lifecycle.internal.BuildThreadFactory;
import org.apache.maven.lifecycle.internal.LifecycleModuleBuilder;
import org.apache.maven.lifecycle.internal.ProjectBuildList;
import org.apache.maven.lifecycle.internal.ReactorBuildStatus;
import org.apache.maven.lifecycle.internal.ReactorContext;
import org.apache.maven.lifecycle.internal.TaskSegment;
import org.apache.maven.lifecycle.internal.builder.Builder;
import org.apache.maven.lifecycle.internal.builder.multithreaded.ConcurrencyDependencyGraph;
import org.apache.maven.project.MavenProject;

/** Maven 3 扩展。仅在本次 reactor 已就绪的项目之间按剩余最长路径排队。 */
@Named("critical")
@Singleton
public final class ReactorBuilder implements Builder {
    private final LifecycleModuleBuilder modules;
    private final Builder standard;

    @Inject
    public ReactorBuilder(LifecycleModuleBuilder modules, @Named("multithreaded") Builder standard) {
        this.modules = modules;
        this.standard = standard;
    }

    @Override
    public void build(MavenSession session, ReactorContext context, ProjectBuildList builds,
                      List<TaskSegment> segments, ReactorBuildStatus status)
            throws ExecutionException, InterruptedException {
        int slots = Math.min(session.getRequest().getDegreeOfConcurrency(), builds.size());
        // 聚合目标和跨任务段调用保留 Maven 原生语义。
        if (slots <= 1 || segments.size() != 1 || segments.get(0).isAggregating()) {
            standard.build(session, context, builds, segments, status);
            return;
        }
        var task = segments.get(0);
        var projects = builds.selectSegment(task);
        var graph = session.getProjectDependencyGraph();
        var dependencies = new ConcurrencyDependencyGraph(builds, graph);
        var weights = remainingWork(graph);
        // -pl 过滤中间项目后，Maven 可能沿不同路径多次返回同一后继。
        var ready = new TreeSet<>(Comparator.<MavenProject>comparingLong(weights::get)
                .reversed().thenComparing(MavenProject::getId));
        ready.addAll(dependencies.getRootSchedulableBuilds());
        session.setParallel(true);
        for (var project : builds) {
            project.getSession().setParallel(true);
        }
        var pool = Executors.newFixedThreadPool(slots, new BuildThreadFactory());
        var done = new ExecutorCompletionService<MavenProject>(pool);
        String appReady = session.getUserProperties().getProperty("reactor.appReady");
        int running = 0;
        try {
            while (!status.isHalted() && (!ready.isEmpty() || running > 0)) {
                // 只派发空闲位置。新就绪的长路径可在下一个位置释放时立即开始。
                while (running < slots && !ready.isEmpty() && !status.isHalted()) {
                    var project = ready.pollFirst();
                    var child = projects.get(project).getSession();
                    done.submit(() -> {
                        modules.buildProject(child, session, context, project, task);
                        return project;
                    });
                    running++;
                }
                if (running > 0) {
                    var completed = done.take().get();
                    if (appReady != null && "top.sywyar.lovepopup".equals(completed.getGroupId())
                            && "PixivDownload".equals(completed.getArtifactId())
                            && session.getResult().getBuildSummary(completed) instanceof BuildSuccess) {
                        try {
                            Files.createFile(Path.of(appReady));
                        } catch (IOException failure) {
                            throw new UncheckedIOException("Cannot signal App installation", failure);
                        }
                    }
                    ready.addAll(dependencies.markAsFinished(completed));
                    running--;
                }
            }
            if (!status.isHalted() && !dependencies.getUnfinishedProjects().isEmpty()) {
                throw new IllegalStateException("Incomplete reactor: " + dependencies.getUnfinishedProjects());
            }
        } finally {
            pool.shutdown();
            pool.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
        }
    }

    private static Map<MavenProject, Long> remainingWork(ProjectDependencyGraph graph) {
        var cost = new HashMap<MavenProject, Long>();
        var sorted = graph.getSortedProjects();
        for (int i = sorted.size() - 1; i >= 0; i--) {
            var project = sorted.get(i);
            int weight = Integer.parseInt(project.getProperties().getProperty("reactor.weight", "1"));
            if (weight < 1) {
                throw new IllegalArgumentException("Non-positive reactor.weight for " + project.getId());
            }
            long longest = 0;
            for (var child : graph.getDownstreamProjects(project, false)) {
                longest = Math.max(longest, cost.get(child));
            }
            cost.put(project, weight + longest);
        }
        return cost;
    }
}
