import org.junit.platform.launcher.*;
import org.junit.platform.launcher.core.*;
import org.junit.platform.launcher.listeners.*;
import org.junit.platform.engine.discovery.DiscoverySelectors;

/** 精简的 JUnit Platform 运行器，用于 Maven 无法下载 surefire 的环境。 */
public class RunTests {
    public static void main(String[] args) {
        LauncherDiscoveryRequestBuilder builder = LauncherDiscoveryRequestBuilder.request();
        for (String arg : args) builder.selectors(DiscoverySelectors.selectClass(arg));
        Launcher launcher = LauncherFactory.create();
        SummaryGeneratingListener listener = new SummaryGeneratingListener();
        launcher.execute(builder.build(), listener, new TestExecutionListener() {
            @Override
            public void executionStarted(TestIdentifier id) {
                if (id.isTest()) System.out.println("- " + id.getDisplayName());
            }
        });
        TestExecutionSummary summary = listener.getSummary();
        summary.printFailuresTo(new java.io.PrintWriter(System.out), 30);
        System.out.printf("tests run: %d, failed: %d, skipped: %d%n", summary.getTestsStartedCount(), summary.getTestsFailedCount(), summary.getTestsSkippedCount());
        System.exit(summary.getTotalFailureCount() == 0 ? 0 : 1);
    }
}
