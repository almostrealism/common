/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.node;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@link ContainerLauncher} of an {@link AccountNode}: it starts each job's worker as
 * another account of the host, through {@code sudo}, by running the installed account
 * worker script ({@code account-worker.sh}) as that account.
 *
 * <p>{@link #launch(ContainerRequest)} runs
 * {@code sudo -n -H -u <account> --preserve-env=<names> -- <script> run <name>}. The
 * script starts one {@code CodingAgentJobWorker} under the name, which reads the encoded
 * job from standard input. {@code -n} makes a missing sudoers grant fail at once instead
 * of waiting for a password nobody will type; {@code -H} gives the worker the account's
 * own home directory. The forwarded environment is named in {@code --preserve-env} and
 * its values travel in the {@code sudo} process's own environment, never in the argument
 * list. {@link #kill(String)} runs the same script with {@code kill <name>} as the same
 * account, because a process owned by another account cannot be signalled by the Server's
 * own.</p>
 *
 * <p>The host grants this with one sudoers rule, allowing the Server's account to run
 * exactly that script, with the environment it names, as each configured account and no
 * other. Running a job as an account already lets the job do anything that account can,
 * so the grant is exactly as wide as the Node it serves.</p>
 *
 * @author  Michael Murray
 * @see AccountNode
 */
public class AccountProcessLauncher extends ProcessContainerLauncher {

	/** The {@code sudo} executable; an absolute path, so PATH cannot substitute another. */
	private static final String SUDO = "/usr/bin/sudo";

	/** The account each worker runs as. */
	private final String account;

	/** The absolute path of the account worker script the account runs. */
	private final String workerScript;

	/**
	 * @param account       the account each worker runs as; never {@code null}.
	 * @param workerScript  the absolute path of the account worker script; never {@code null}.
	 */
	public AccountProcessLauncher(String account, String workerScript) {
		this.account = account;
		this.workerScript = workerScript;
	}

	/**
	 * Returns the {@code sudo} invocation that starts the worker for a request: the
	 * account, the names of the environment variables to keep, then the script's
	 * {@code run} mode with the worker name.
	 *
	 * @param request  the worker to start.
	 * @return  the full command line, starting with the {@code sudo} executable.
	 */
	@Override
	List<String> runCommand(ContainerRequest request) {
		List<String> command = sudoCommand(String.join(",", request.env().keySet()));
		command.add("run");
		command.add(request.name());
		return command;
	}

	/**
	 * Returns the {@code sudo} invocation that stops the named worker and everything it
	 * started, run as the account the worker runs as.
	 *
	 * @param name  the worker to stop.
	 * @return  the full command line, starting with the {@code sudo} executable.
	 */
	@Override
	List<String> killCommand(String name) {
		List<String> command = sudoCommand("");
		command.add("kill");
		command.add(name);
		return command;
	}

	/**
	 * Begins a command line that runs the account worker script as {@link #account},
	 * keeping the named environment variables.
	 *
	 * @param preserved  the comma-separated variable names to keep, or empty for none.
	 * @return  a mutable command line ending with the script, ready for its mode arguments.
	 */
	private List<String> sudoCommand(String preserved) {
		List<String> command = new ArrayList<>();
		command.add(SUDO);
		command.add("-n");
		command.add("-H");
		command.add("-u");
		command.add(account);
		if (!preserved.isEmpty()) {
			command.add("--preserve-env=" + preserved);
		}
		command.add("--");
		command.add(workerScript);
		return command;
	}
}
