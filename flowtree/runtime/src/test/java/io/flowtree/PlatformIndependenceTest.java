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

package io.flowtree;

import io.flowtree.controller.JobCustody;
import io.flowtree.job.Job;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Keeps the FlowTree platform independent of the controller and of the jobs it runs.
 *
 * <p>The platform is the job-execution network: {@link Server} and the other {@code Server*}
 * classes of {@code io.flowtree}, and the packages {@code msg}, {@code node}, {@code fs},
 * {@code behavior}, {@code scheduler}, {@code www} and {@code aws}. It runs any {@link Job}
 * and knows nothing about the controller that may have submitted it. Only a job may talk to
 * a controller, so the job packages ({@code jobs}, {@code git}, {@code airflow}) may refer to
 * neither the controller packages nor the platform's view of them.</p>
 *
 * <p>Four checks read every compiled class of this module (and {@code io.flowtree.job} from
 * the API module) and every main source file:</p>
 * <ol>
 *   <li>no platform class refers to a controller or job class;</li>
 *   <li>no job class refers to a controller class;</li>
 *   <li>no platform class holds a controller path, port or environment name, or uses an HTTP
 *       client;</li>
 *   <li>no platform field or method, and none of the {@link Job} API, is named for a
 *       controller or a workstream.</li>
 * </ol>
 *
 * <p>Each allowlist below is a ratchet. An entry that is no longer needed fails the test, so
 * it is deleted when its cause goes; a new entry is a change for review, never a way to make
 * this test pass.</p>
 *
 * @author Michael Murray
 */
public class PlatformIndependenceTest extends TestSuiteBase {

	/** The packages, under {@code io/flowtree}, that are the platform besides the {@code Server*} classes. */
	private static final List<String> PLATFORM_PACKAGES =
			List.of("msg", "node", "fs", "behavior", "scheduler", "www", "aws");

	/** The packages, under {@code io/flowtree}, of the controller. */
	private static final List<String> CONTROLLER_PACKAGES = List.of(
			"controller", "api", "slack", "workstream", "channel", "submission", "tracker", "github");

	/** The packages, under {@code io/flowtree}, of the jobs the platform runs. */
	private static final List<String> JOB_PACKAGES = List.of("jobs", "git", "airflow", "python");

	/** The packages, under {@code io/flowtree}, that platform classes may not refer to. */
	private static final List<String> PLATFORM_TARGETS =
			Stream.concat(CONTROLLER_PACKAGES.stream(), JOB_PACKAGES.stream()).toList();

	/** The packages, under {@code io/flowtree}, whose classes are jobs. */
	private static final List<String> JOB_SOURCE_PACKAGES = List.of("jobs", "git", "airflow");

	/**
	 * Platform references to job classes that are still allowed. {@code ServerLauncher}
	 * falls back to the Airflow job factory when a server is started with one argument.
	 */
	private static final Set<String> PLATFORM_REFERENCE_ALLOWLIST = Set.of(
			"io/flowtree/ServerLauncher -> io/flowtree/airflow/AirflowJobFactory");

	/** Text that names a controller endpoint, port or environment. */
	private static final List<String> CONTROLLER_STRINGS = List.of(
			"/api/", "/workstreams/", ":7780", "/claim",
			"AR_CONTROLLER_URL", "AR_WORKSTREAM_ID", "AR_WORKSTREAM_URL");

	/** Classes, or package prefixes ending in {@code /}, that are HTTP clients. */
	private static final List<String> HTTP_CLIENTS = List.of(
			"java/net/HttpURLConnection", "javax/net/ssl/HttpsURLConnection", "java/net/URLConnection",
			"java/net/http/", "org/apache/http/", "org/apache/hc/", "okhttp3/",
			"org/eclipse/jetty/client/", "org/almostrealism/event/DefaultHttpEventDelivery",
			"com/amazonaws/", "software/amazon/awssdk/");

	/** Methods that open a connection to a URL. */
	private static final List<String> URL_READS = List.of("java/net/URL.openStream", "java/net/URL.openConnection");

	/**
	 * Platform uses of HTTP clients and URL reads that are allowed, none of which reaches a
	 * controller: resources loaded from a URL given at start-up, and the AWS SDK clients.
	 */
	private static final Set<String> HTTP_CLIENT_ALLOWLIST = Set.of(
			"io/flowtree/Server -> java/net/URL.openStream",
			"io/flowtree/Server -> com/amazonaws/",
			"io/flowtree/node/Client -> java/net/URL.openStream",
			"io/flowtree/fs/DistributedResource -> java/net/URL.openStream",
			"io/flowtree/aws/Encryptor -> com/amazonaws/",
			"io/flowtree/aws/KMSEngine -> com/amazonaws/",
			"io/flowtree/aws/CognitoLogin -> com/amazonaws/");

	/** Words no platform or {@link Job} API member name may contain. */
	private static final List<String> CONTROLLER_WORDS = List.of("controller", "workstream");

	/** Comments, string and character literals and text blocks in Java source. */
	private static final Pattern COMMENT_OR_LITERAL = Pattern.compile(
			"\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'"
					+ "|//[^\\n]*|/\\*[\\s\\S]*?\\*/");

	/** A qualified name under {@code io.flowtree} in Java source. */
	private static final Pattern FLOWTREE_NAME = Pattern.compile("\\bio\\.flowtree\\.([\\w$]+(?:\\.[\\w$*]+)*)");

	/** No platform class refers to a controller or job class, in its compiled form or its source. */
	@Test(timeout = 120000)
	public void platformRefersToNoControllerOrJobClass() {
		Set<String> found = referenceViolations(platformClasses(), PLATFORM_TARGETS);
		found.addAll(sourceReferenceViolations(platformSources(), PLATFORM_TARGETS));
		assertAllowed("Platform classes refer to controller or job classes", found, PLATFORM_REFERENCE_ALLOWLIST);
	}

	/** No job class refers to a controller class, in its compiled form or its source. */
	@Test(timeout = 120000)
	public void jobsReferToNoControllerClass() {
		List<ClassFile> jobs = runtimeClasses().stream()
				.filter(c -> JOB_SOURCE_PACKAGES.stream().anyMatch(p -> c.isIn("io/flowtree/" + p)))
				.collect(Collectors.toList());
		Assert.assertFalse("No job classes were found", jobs.isEmpty());

		Set<String> found = referenceViolations(jobs, CONTROLLER_PACKAGES);
		found.addAll(sourceReferenceViolations(sourcesIn(JOB_SOURCE_PACKAGES), CONTROLLER_PACKAGES));
		assertAllowed("Job classes refer to controller classes", found, Set.of());
	}

	/** No platform class names a controller endpoint, port or environment, or uses an HTTP client. */
	@Test(timeout = 120000)
	public void platformHoldsNoControllerAddressOrHttpClient() {
		List<ClassFile> platform = platformClasses();
		assertAllowed("Platform classes hold controller addresses", stringViolations(platform), Set.of());
		assertAllowed("Platform classes use HTTP clients", httpClientViolations(platform), HTTP_CLIENT_ALLOWLIST);
	}

	/** No platform field or method, and no member of the {@link Job} API, is named for a controller or workstream. */
	@Test(timeout = 120000)
	public void platformMembersAreNotNamedForTheController() {
		List<ClassFile> classes = new ArrayList<>(platformClasses());
		List<ClassFile> jobApi = ClassFile.readAll(classPathEntry(Job.class)).stream()
				.filter(c -> c.isIn("io/flowtree/job"))
				.collect(Collectors.toList());
		Assert.assertFalse("The job API classes were not found", jobApi.isEmpty());
		classes.addAll(jobApi);

		assertAllowed("Platform members are named for the controller", nameViolations(classes), Set.of());
	}

	/**
	 * The checks find each kind of violation in a class written to have them, so a check that
	 * silently stops reading a class cannot pass the tests above.
	 */
	@Test(timeout = 60000)
	public void checksDetectEachKindOfViolation() throws IOException {
		ClassFile fixture;
		try (InputStream in = PlatformIndependenceTest.class.getResourceAsStream(
				"PlatformIndependenceTest$ControllerAwareFixture.class")) {
			Assert.assertNotNull(in);
			fixture = new ClassFile(in.readAllBytes());
		}

		String name = "io/flowtree/PlatformIndependenceTest";
		List<ClassFile> classes = List.of(fixture);
		Assert.assertEquals(Set.of(name + " -> io/flowtree/controller/JobCustody"),
				referenceViolations(classes, CONTROLLER_PACKAGES));
		Assert.assertEquals(Set.of(name + " -> http://localhost:7780/api/jobs/1/claim"), stringViolations(classes));
		Assert.assertEquals(Set.of(name + " -> java/net/HttpURLConnection", name + " -> java/net/URL.openStream"),
				httpClientViolations(classes));
		Assert.assertEquals(Set.of(name + " -> workstreamUrl", name + " -> openController"), nameViolations(classes));
	}

	/** Source references are found in code, and not in comments, string literals or text blocks. */
	@Test(timeout = 60000)
	public void sourceReferencesIgnoreCommentsAndLiterals() {
		String source = "package io.flowtree.node;\n"
				+ "import io.flowtree.controller.JobCustody;\n"
				+ "import io.flowtree.slack.*;\n"
				+ "/** See {@link io.flowtree.workstream.Workstream}. */\n"
				+ "class Example { // io.flowtree.api.FlowTreeApiEndpoint\n"
				+ "  String s = \"io.flowtree.tracker.Task\";\n"
				+ "  char c = '\"'; Object o = io.flowtree.jobs.CodingAgentJob.class;\n"
				+ "  String t = \"\"\"\n    io.flowtree.channel.Channel\n    \"\"\";\n"
				+ "  /* io.flowtree.github.PullRequest */ }\n";

		Assert.assertEquals(Set.of("io/flowtree/node/Example -> io/flowtree/controller/JobCustody",
						"io/flowtree/node/Example -> io/flowtree/slack/*",
						"io/flowtree/node/Example -> io/flowtree/jobs/CodingAgentJob/class"),
				sourceReferenceViolations(List.of(new Source("io/flowtree/node/Example", source)),
						PLATFORM_TARGETS));
	}

	/**
	 * Returns each reference from one of the given classes to a class in one of the target
	 * packages, as {@code source -> target} with top-level binary names.
	 */
	private static Set<String> referenceViolations(List<ClassFile> classes, List<String> targets) {
		Set<String> found = new TreeSet<>();
		for (ClassFile c : classes) {
			for (String referenced : c.getReferencedClasses()) {
				if (inPackages(referenced, targets)) {
					int nested = referenced.indexOf('$');
					found.add(c.getTopLevelName() + " -> " + (nested < 0 ? referenced : referenced.substring(0, nested)));
				}
			}
		}

		return found;
	}

	/**
	 * Returns each qualified name, in the code of the given sources, of a class in one of the
	 * target packages, as {@code source -> target} with {@code /} separators.
	 */
	private static Set<String> sourceReferenceViolations(List<Source> sources, List<String> targets) {
		Set<String> found = new TreeSet<>();
		for (Source source : sources) {
			source.getFlowTreeNames().stream()
					.filter(target -> inPackages(target, targets))
					.forEach(target -> found.add(source.name() + " -> " + target));
		}

		return found;
	}

	/** Returns each string constant of the given classes that names a controller endpoint, port or environment. */
	private static Set<String> stringViolations(List<ClassFile> classes) {
		Set<String> found = new TreeSet<>();
		for (ClassFile c : classes) {
			c.getStringsContaining(CONTROLLER_STRINGS).forEach(s -> found.add(c.getTopLevelName() + " -> " + s));
		}

		return found;
	}

	/** Returns each HTTP client and URL read the given classes use, as {@code class -> client}. */
	private static Set<String> httpClientViolations(List<ClassFile> classes) {
		Set<String> found = new TreeSet<>();
		for (ClassFile c : classes) {
			HTTP_CLIENTS.stream().filter(c::refersTo).forEach(h -> found.add(c.getTopLevelName() + " -> " + h));
			URL_READS.stream().filter(c::calls).forEach(r -> found.add(c.getTopLevelName() + " -> " + r));
		}

		return found;
	}

	/** Returns each field or method of the given classes whose name contains a controller word. */
	private static Set<String> nameViolations(List<ClassFile> classes) {
		Set<String> found = new TreeSet<>();
		for (ClassFile c : classes) {
			c.getMembersNamed(CONTROLLER_WORDS).forEach(m -> found.add(c.getTopLevelName() + " -> " + m));
		}

		return found;
	}

	/**
	 * Fails unless the found violations are exactly allowed ones, and every allowed one is
	 * still found, so that an allowlist only shrinks.
	 */
	private static void assertAllowed(String message, Set<String> found, Set<String> allowed) {
		Set<String> unexpected = new TreeSet<>(found);
		unexpected.removeAll(allowed);
		Assert.assertTrue(message + ": " + unexpected, unexpected.isEmpty());

		Set<String> stale = new TreeSet<>(allowed);
		stale.removeAll(found);
		Assert.assertTrue("Allowlist entries no longer needed, delete them: " + stale, stale.isEmpty());
	}

	/** Returns whether a binary name with {@code /} separators is in one of the given {@code io/flowtree} packages. */
	private static boolean inPackages(String name, List<String> packages) {
		return packages.stream().anyMatch(p -> name.startsWith("io/flowtree/" + p + "/"));
	}

	/** Returns whether a binary name with {@code /} separators is a platform class. */
	private static boolean isPlatform(String name) {
		String rest = name.substring("io/flowtree/".length());
		return (!rest.contains("/") && rest.startsWith("Server")) || inPackages(name, PLATFORM_PACKAGES);
	}

	/** Returns the compiled classes of this module. */
	private static List<ClassFile> runtimeClasses() {
		List<ClassFile> classes = ClassFile.readAll(classPathEntry(Server.class));
		Assert.assertTrue("The module's classes were not found", classes.size() > 100);
		return classes;
	}

	/** Returns the compiled platform classes of this module. */
	private static List<ClassFile> platformClasses() {
		List<ClassFile> platform = runtimeClasses().stream()
				.filter(c -> c.isIn("io/flowtree") && isPlatform(c.getName()))
				.collect(Collectors.toList());
		Assert.assertTrue("The platform classes were not found", platform.size() > 20);
		return platform;
	}

	/** Returns the main sources of the platform classes of this module. */
	private static List<Source> platformSources() {
		List<Source> platform = allSources().stream()
				.filter(s -> s.name().startsWith("io/flowtree/") && isPlatform(s.name()))
				.collect(Collectors.toList());
		Assert.assertTrue("The platform sources were not found", platform.size() > 20);
		return platform;
	}

	/** Returns the main sources of this module in the given {@code io/flowtree} packages. */
	private static List<Source> sourcesIn(List<String> packages) {
		List<Source> sources = allSources().stream()
				.filter(s -> inPackages(s.name(), packages))
				.collect(Collectors.toList());
		Assert.assertFalse("No sources were found in " + packages, sources.isEmpty());
		return sources;
	}

	/** Returns every main source file of this module, found beside its compiled classes. */
	private static List<Source> allSources() {
		Path classes = classPathEntry(Server.class);
		Path root = classes.getParent().getParent().resolve("src/main/java");
		Assert.assertTrue("The module's sources were not found at " + root, Files.isDirectory(root));

		try (Stream<Path> files = Files.walk(root)) {
			List<Source> sources = new ArrayList<>();
			for (Path file : (Iterable<Path>) files::iterator) {
				String path = root.relativize(file).toString().replace('\\', '/');
				if (path.endsWith(".java")) {
					sources.add(new Source(path.substring(0, path.length() - 5), Files.readString(file)));
				}
			}
			return sources;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Returns the class-path entry, a directory or a jar, that a class was loaded from. */
	private static Path classPathEntry(Class<?> type) {
		try {
			return Paths.get(type.getProtectionDomain().getCodeSource().getLocation().toURI());
		} catch (URISyntaxException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * A main source file.
	 *
	 * @param name the path of the file under the source root, without {@code .java}
	 * @param text the content of the file
	 */
	private record Source(String name, String text) {
		/**
		 * Returns the names under {@code io.flowtree} that the code of this file uses, with
		 * {@code /} separators. Comments, string and character literals and text blocks are
		 * removed first, so a javadoc link or a message naming a class is not a use of it.
		 */
		Set<String> getFlowTreeNames() {
			Set<String> names = new TreeSet<>();
			Matcher m = FLOWTREE_NAME.matcher(COMMENT_OR_LITERAL.matcher(text).replaceAll(" "));
			while (m.find()) names.add("io/flowtree/" + m.group(1).replace('.', '/'));
			return names;
		}
	}

	/** A class with one violation of each kind, read by {@link #checksDetectEachKindOfViolation()}. */
	static final class ControllerAwareFixture {
		/** Uses a controller-side type and an HTTP client, under a name that mentions a workstream. */
		String workstreamUrl(JobCustody custody, HttpURLConnection connection) {
			return custody + " " + connection;
		}

		/** Reads from a controller endpoint, under a name that mentions the controller. */
		InputStream openController() throws IOException {
			return new URL("http://localhost:7780/api/jobs/1/claim").openStream();
		}
	}
}
