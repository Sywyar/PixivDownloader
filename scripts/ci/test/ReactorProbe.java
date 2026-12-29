package build;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.maven.eventspy.AbstractEventSpy;
import org.apache.maven.execution.ExecutionEvent;

/** Observe real lifecycle events without depending on Maven's console output. */
@Named
@Singleton
public final class ReactorProbe extends AbstractEventSpy {
    private final CountDownLatch pair = new CountDownLatch(2);

    @Override
    public void onEvent(Object event) throws Exception {
        if (!(event instanceof ExecutionEvent e) || e.getProject() == null) return;
        switch (e.getType()) {
            case ProjectStarted, ProjectFailed, ProjectSkipped, ProjectSucceeded -> {
                var id = e.getProject().getArtifactId();
                record(id + " " + e.getType());
                // Hold the first two independent projects until both workers have actually started.
                if (e.getType() == ExecutionEvent.Type.ProjectStarted) {
                    pair.countDown();
                    if (!pair.await(10, TimeUnit.SECONDS)) record("serial execution");
                }
            }
            default -> { }
        }
    }

    private synchronized void record(String line) throws Exception {
        Files.writeString(Path.of("events"), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
