package dev.taskpilot;

import org.junit.jupiter.api.Test;

/** The same executable suites also run with build.py when Maven is offline. */
class MavenSuiteTest {
    @Test void approvals() throws Exception { AgentTest.main(new String[0]); }
    @Test void replay() throws Exception { ScheduleReplay.main(new String[0]); }
    @Test void conversations() throws Exception { ConversationTest.main(new String[0]); }
    @Test void recovery() throws Exception { RecoveryTest.main(new String[0]); }
    @Test void workspace() throws Exception { WorkspaceTest.main(new String[0]); }
    @Test void agent() throws Exception { AgentLoopTest.main(new String[0]); }
    @Test void sessions() { SessionTest.main(new String[0]); }
    @Test void routing() throws Exception { AgentRouteTest.main(new String[0]); }
    @Test void planning() throws Exception { AgentPlannerTest.main(new String[0]); }
    @Test void http() throws Exception { AgentServerTest.main(new String[0]); }
}
