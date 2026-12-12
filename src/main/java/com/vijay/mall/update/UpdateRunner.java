package com.vijay.mall.update;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Starts the downloaded installer. It cannot be a child of this server, because the installer stops the server and everything it started;
 * so it runs as the Windows scheduled task the installer registered ({@code scripts\run-update.ps1}, as SYSTEM, on demand only).
 */
@Component
public class UpdateRunner {
  private final String task;

  /** Creates the runner; a blank task name means this server was not set up by the Windows installer. */
  public UpdateRunner(@Value("${app.update.task:}") String task) { this.task = task == null ? "" : task.trim(); }

  /** Whether an installer can be started here. */
  public boolean available() { return !task.isEmpty(); }

  /** Starts the task; returns as soon as Windows has accepted it. */
  public void start() throws IOException, InterruptedException {
    Process p = new ProcessBuilder("schtasks.exe", "/Run", "/TN", task).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    if (!p.waitFor(30, TimeUnit.SECONDS)) {
      p.destroyForcibly();
      throw new IOException("Windows did not start the update task");
    }
    if (p.exitValue() != 0) throw new IOException("Windows could not start the update task (code " + p.exitValue() + ")");
  }
}
