/*
 * Copyright 2020 Michael Murray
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

import io.flowtree.Server;
import io.flowtree.fs.OutputServer;
import io.flowtree.job.Job;
import io.flowtree.job.JobFactory;
import io.flowtree.msg.Connection;
import io.flowtree.msg.Message;
import io.flowtree.msg.NodeProxy;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.RSSFeed;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.almostrealism.util.Chart;

import javax.swing.*;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.SocketException;
import java.text.DecimalFormat;
import java.text.NumberFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;

/**
 * A {@link Node} represents a member of the distributed network
 * which can process one {@link Job} at a time. A {@link Node} is
 * tied to a parent {@link NodeGroup} and is assigned an id that
 * is unique for that parent.
 *
 * <h2>Threads</h2>
 * <p>Each Node runs two threads:</p>
 * <ul>
 *   <li><b>Worker thread</b> -- pulls jobs from the queue, checks
 *       label requirements via {@link #satisfies(Map)}, and either
 *       executes the job or puts it back in the queue for relay.</li>
 *   <li><b>Activity thread</b> -- manages peer {@link Connection}
 *       establishment and relays excess jobs to peers. This is the
 *       only mechanism that moves jobs between Nodes on different
 *       Servers.</li>
 * </ul>
 *
 * <h2>Job Routing</h2>
 * <p>{@link io.flowtree.node.NodeGroup} routes each incoming job to the most
 * appropriate child Node via {@code routeJob()}: a Node whose labels satisfy
 * the job's requirements is preferred; if none exists locally the job goes to
 * the NodeGroup's built-in relay Node. A worker Node that still receives a
 * mismatched job (e.g. via a direct peer connection) relays it to its parent
 * NodeGroup for re-routing rather than re-queuing to itself.</p>
 *
 * <h2>Relay Nodes</h2>
 * <p>A Node with the label {@code role:relay} never executes jobs.
 * The worker thread is not started on relay Nodes (the
 * {@link #addJob(Job)} method skips worker startup when
 * {@code role:relay} is set). Jobs accumulate in the queue and are
 * moved exclusively by the relay loop in the activity thread until a
 * capable peer connection becomes available.</p>
 *
 * @author  Michael Murray
 * @see NodeGroup
 * @see Connection
 * @see <a href="../docs/node-relay.md">Node Relay and Job Routing</a>
 */
// TODO  Implement JobQueue
public class Node implements Runnable, ThreadFactory, ConsoleFeatures {
	/** Shared {@link Random} instance used for probabilistic relay and connection decisions. */
	public static Random random = new Random();

	/** Longest an idle worker thread waits for a new job before re-checking failed jobs. */
	private static final long IDLE_POLL_MILLIS = 5000;

	/** Formatter for decimal values (three decimal places) used in status output. */
	protected NumberFormat dFormat = new DecimalFormat("#.000");

	/**
	 * When {@code true}, the RSS log entry for each status message includes the full
	 * node status block in addition to the message headline.
	 */
	protected boolean verboseNews = true;

	/**
	 * When {@code true}, extra diagnostic output is written to stdout (e.g. peer
	 * selection decisions during relay).
	 */
	protected boolean verbose = false;

	/**
	 * When {@code true}, peer selection for relay is weighted by the activity rating
	 * reported by each remote node group, favouring the least-busy peer.
	 * When {@code false}, peers are selected uniformly at random.
	 */
	protected boolean weightPeers = false;

	/**
	 * Minimum sleep interval between activity-thread iterations, in milliseconds, that
	 * every Node starts with; {@link #setSleep(int)} raises any shorter request to it.
	 */
	public static final int MIN_SLEEP_MILLIS = 5000;

	/** Minimum sleep interval between activity-thread iterations, in milliseconds. */
	protected double minSleep = MIN_SLEEP_MILLIS;

	/**
	 * Coefficient that caps the maximum sleep interval as a multiple of
	 * {@link #minSleep}.  The effective maximum is {@code minSleep * maxSleepC}.
	 * May be overridden by the parent {@link NodeGroup}.
	 */
	private double maxSleepC = 300;

	/**
	 * Coefficient ({@code activitySleepC}) and offset ({@code activitySleepO}) that
	 * control how the activity rating of this node is translated into a sleep interval.
	 * The next sleep value is computed as
	 * {@code currentSleep * (activitySleepC / (activityRating + activitySleepO) - ...)}.
	 */
	private double activitySleepC = 1.2, activitySleepO = -0.4;

	/**
	 * Contribution of the parent NodeGroup's peer-activity ratio to the sleep
	 * adjustment formula.  A value of {@code 0.0} disables this influence.
	 */
	private double peerActivitySleepC = 0.0;

	/**
	 * Scaling constant used in the activity-rating calculation:
	 * {@code 1 + (jobs - minJobs) / (activityC * maxJobs)}.
	 */
	private final double activityC = 2.0;

	/**
	 * Minimum job-queue fill ratio (relative to {@link #maxJobs}) below which relay
	 * is suppressed.  Updated by {@link #setMinimumJobP(double)}.
	 */
	private double minJobP = 0.4;

	/**
	 * Coefficient added to the relay probability based on the fraction of peer
	 * connections currently in use.  Encourages relay when the node is well-connected.
	 */
	private double peerRelayC = 0.2;

	/**
	 * Probability (0.0–1.0) that a relay attempt routes the job to the parent
	 * {@link NodeGroup} rather than to a random peer connection.
	 */
	private double parentalRelayP = 0.0;

	/**
	 * Fraction of the parent {@link NodeGroup}'s sleep time that is added to this
	 * node's own sleep interval each iteration.  Currently fixed at {@code 0.0}.
	 */
	private final double parentalSleepP = 0.0;

	/**
	 * Backward-compatible alias for {@link NodeActivityListener}.
	 * All method declarations live in the parent interface; this alias exists
	 * solely so that pre-existing {@code implements Node.ActivityListener} and
	 * {@code Node.ActivityListener} type references continue to compile.
	 */
	public interface ActivityListener extends NodeActivityListener { }
	
	/** The {@link NodeGroup} that owns and coordinates this node. May be {@code null} for standalone nodes (which do not execute jobs). */
	protected NodeGroup parent;

	/** Immutable identifier that is unique within the parent {@link NodeGroup}. */
	private final int id;

	/**
	 * Minimum number of jobs that should remain in the queue before relay is
	 * suppressed.  Below this threshold the node prefers to keep jobs locally
	 * rather than forwarding them to peers.
	 */
	private int minJobs;

	/**
	 * Maximum number of jobs the queue may hold before the node aggressively
	 * relays to peers (doubles the relay probability).
	 */
	private int maxJobs;

	/** Maximum number of peer {@link Connection}s this node will maintain simultaneously. */
	private final int maxPeers;

	/**
	 * Maximum number of failed job encodings to retain for retry.
	 * A value of {@code 0} disables the failed-job retry mechanism.
	 */
	private int maxFailedJobs;

	/**
	 * Base relay probability ({@code relay}) and base connect probability ({@code connect})
	 * used in the activity loop.  Both are values in [0.0, 1.0].
	 */
	private double relay, connect;

	/** Set of active {@link Connection} objects representing peer nodes. */
	private final Set peers;

	/** Ordered queue of jobs waiting to be executed or relayed by this node. */
	protected final List<Job> jobs;

	/** List of {@link ActivityListener} objects notified on state transitions. */
	protected List listeners;

	/**
	 * List of encoded (String) job representations that failed during execution.
	 * Jobs are decoded and retried when the queue is empty.
	 * {@code null} when the failed-job retry mechanism is disabled.
	 */
	protected List failedJobs;

	/**
	 * {@code stop} signals the activity thread to exit its loop on the next iteration.
	 * {@code working} is {@code true} while the worker thread is executing a job.
	 */
	private boolean stop, working;

	/** Current sleep interval (milliseconds) used between activity-thread iterations. */
	private int sleep;

	/**
	 * Sleep-duration strip chart displayed in the status HTML. The relay- and
	 * connect-probability charts and their accumulators live in
	 * {@link NodeStatusRenderer}, which owns the status page; this one remains
	 * here because {@link NodeGroup} populates it directly.
	 */
	protected Chart sleepGraph;

	/**
	 * Renders this node's HTML status page and owns the display-only relay and
	 * connect probability charts it draws.
	 */
	private final NodeStatusRenderer statusRenderer = new NodeStatusRenderer(this);

	/**
	 * Running sum ({@code sleepSum}) and total sum ({@code totalSleepSum}) of sleep
	 * intervals recorded across iterations, used for computing average sleep time.
	 */
	protected double sleepSum, totalSleepSum;

	/**
	 * Sample count for the current sleep window ({@code sleepDiv}) and for the
	 * full lifetime of this node ({@code totalSleepDiv}).
	 */
	protected int sleepDiv, totalSleepDiv;

	/** Cumulative wall-clock time in milliseconds spent executing jobs. */
	private long totalWorkTime;

	/** Cumulative wall-clock time in milliseconds spent on relay and connection activity. */
	private long totalComTime;

	/** Total number of jobs successfully completed by the worker thread. */
	private int totalJobs;

	/** Total number of jobs that threw an exception during execution. */
	private int totalErrJobs;

	/** Total number of jobs relayed to peers or to the parent NodeGroup. */
	private int totalRelay;

	/** Counter used to assign unique names to threads created by {@link #newThread(Runnable)}. */
	private int threadCount;

	/** The activity thread: manages peer connections and periodic relay decisions. */
	private final Thread nodeThread;

	/**
	 * The worker thread: pulls jobs from the queue and executes them one at a time.
	 * Set to {@code null} when this node has no parent (i.e. it is a standalone coordinator
	 * that never executes jobs directly).
	 */
	private Thread worker;

	/**
	 * Single-thread {@link ExecutorService} provided to each {@link Job} for internal
	 * parallelism.  Threads are named via {@link #newThread(Runnable)}.
	 */
	private ExecutorService pool;

	/** The {@link Job} currently being executed by the worker thread, or {@code null} if idle. */
	private Job currentJob;

	/** Optional Swing label used to display the most recent status message in a UI. */
	private JLabel label;

	/** The last status message produced by {@link #displayMessage(String, String)}, used to clear the UI label. */
	private String lastMessage;

	/** Human-readable name for this node, used in log and status output. */
	private String name;

	/** File path for the RSS log file written by {@link #writeLogFile(int)}. */
	protected String rssfile;

	/** RSS feed used for structured log output; shared with the parent {@link NodeGroup}. */
	protected RSSFeed log;

	/**
	 * Capability labels assigned to this node (e.g. {@code "platform" -> "macos"}).
	 * Used by {@link #satisfies(Map)} to determine whether this node may execute a
	 * given job's requirements.  Insertion order is preserved.
	 */
	private final Map<String, String> labels = new LinkedHashMap<>();

	/**
	 * Sets a label describing a capability of this Node.
	 *
	 * @param key   the label key (e.g. "platform")
	 * @param value the label value (e.g. "macos")
	 */
	public void setLabel(String key, String value) {
		labels.put(key, value);
	}

	/**
	 * Returns an unmodifiable view of the labels assigned to this Node.
	 *
	 * @return the labels map
	 */
	public Map<String, String> getLabels() {
		return Collections.unmodifiableMap(labels);
	}

	/**
	 * Returns {@code true} if this node's capability labels satisfy the given
	 * requirements.  Relay nodes (role=relay) always return {@code false}.
	 * Delegates to {@link NodeLabelMatcher#satisfies}.
	 *
	 * @param requirements the required label key-value pairs
	 * @return true if every requirement is matched by this node's labels
	 */
	public boolean satisfies(Map<String, String> requirements) {
		return NodeLabelMatcher.satisfies(labels, requirements);
	}

	/**
	 * Constructs a new Node object using the specified parent and id.
	 * 
	 * @param parent  Parent of this Node object. If set to null this node
	 *                will not start a thread for completing jobs.
	 * @param id  Integer id unique for the specified parent.
	 * @param maxJobs  Maximum number of jobs stored by this node before it starts sending jobs to peers.
	 * @param maxPeers  Maximum number of peers before this node stops adding connections.
	 */
	public Node(NodeGroup parent, int id, int maxJobs, int maxPeers) {
		this.parent = parent;
		this.id = id;
		this.maxJobs = maxJobs;
		this.maxPeers = maxPeers;
		
		this.peers = new HashSet();
		this.jobs = new ArrayList();
		this.listeners = new ArrayList();

		Client c = Client.getCurrentClient();
		ThreadGroup g = null;
		if (c != null) g = c.getServer().getThreadGroup();
		this.nodeThread = new Thread(g, this, "Node " + this.id + " Activity Thread");
		this.nodeThread.setPriority(Server.MODERATE_PRIORITY);
		
		this.worker = new Thread(() -> {
				while (true) {
					Job j = Node.this.nextJob();
					Node.this.currentJob = j;

					if (j != null) {
						// If this Node cannot satisfy the job's label
						// requirements, relay the job to the parent
						// NodeGroup so it can route it to a capable node.
						// Do NOT re-queue to self: the worker thread would
						// spin at thousands of iterations per second with
						// only Thread.yield() as back-pressure.
						if (!Node.this.satisfies(j.getRequiredLabels())) {
							Node.this.displayMessage("Relaying job "
								+ j.getTaskId()
								+ " -- labels mismatch");
							if (Node.this.parent != null) {
								Node.this.parent.addJob(j);
							}
							continue;
						}

						long start = System.currentTimeMillis();

						synchronized (Node.this.listeners) {
							Node.this.working = true;
							Node.this.startedWorking();
						}

						Node.this.working = true;

						boolean complete = false;

						try {
							j.setExecutorService(pool);
							launch(j);
							complete = true;
						} catch (Exception e) {
							if (e instanceof RuntimeException)
								Node.this.displayMessage("Exception while working -- "
															+ e.getMessage());
							else
								Node.this.displayMessage("Exception while working -- ");

							warn(e.getMessage(), e);
							Node.this.totalErrJobs++;
							Node.this.addFailedJob(j.toWire());
						}
						
						Node.this.working = false;
						
						synchronized (Node.this.listeners) {
							Iterator itr = Node.this.listeners.iterator();
							while (itr.hasNext()) ((ActivityListener)itr.next()).stoppedWorking();
							
							if (Node.this.parent != null) {
								itr = Node.this.parent.listeners.iterator();
								while (itr.hasNext()) ((ActivityListener)itr.next()).stoppedWorking();
							}
						}
						
						Node.this.totalJobs++;
						
						long end = System.currentTimeMillis();
						long tot = end - start;
						Node.this.totalWorkTime += tot;
						
						if (complete) {
							Node.this.displayMessage("Completed job " + j + " in " +
											tot / 1000.0 + " seconds.");
						}
					} else {
						Node.this.awaitJob();
					}
				}
		}, "Node " + this.id + " Worker Thread");
		this.worker.setPriority(Server.HIGH_PRIORITY);
		this.worker.setDaemon(true);

		this.pool = Executors.newFixedThreadPool(1, this);
		
		this.setSleep((int)(1.5 * this.minSleep));
		this.setRelayProbability(1.0);
		this.setConnectProbability(0.5);
		this.setMinJobs((int)(this.maxJobs * this.minJobP));
		
		if (this.parent != null) {
			this.rssfile = this.parent.rssfile;
			this.log = this.parent.log;
		} else {
			this.worker = null;
		}
		
		this.setName("Node " + this.id);
	}

	/**
	 * Executes a job that this node has dequeued and found it {@link #satisfies
	 * satisfies}. This is the seam that distinguishes one {@link NodeKind} from
	 * another: the native Node runs the job in-process on the worker thread, which
	 * is today's behaviour; a Node kind that delegates work to an isolated runtime
	 * (e.g. a container) overrides this method to hand the job to that runtime and
	 * map its outcome back onto the job's completion.
	 *
	 * <p>The job has already been {@link #nextJob() prepared} and assigned an
	 * executor service. An exception thrown here is caught by the worker thread,
	 * which records the job as failed via {@link #addFailedJob(String)}.</p>
	 *
	 * @param j  the job to execute; never {@code null}
	 * @throws Exception  if execution fails
	 */
	protected void launch(Job j) throws Exception {
		j.run();
	}

	/**
	 * Starts the thread that manages the activity of this node.
	 */
	public Node start() {
		this.stop = false;
		this.nodeThread.start();
		return this;
	}
	
	/**
	 * Stops the thread that manages the activity of this node.
	 */
	public void stop() {
		this.stop = true;
		this.nodeThread.interrupt();
	}
	
	/**
	 * Returns true if the thread that manages the activity of this node is alive.
	 *
	 * @return  True if the thread that manages the activity of this node is alive.
	 */
	public boolean isAlive() { return this.nodeThread.isAlive(); }
	
	/**
	 * Registers an {@link ActivityListener} to receive callbacks for iteration,
	 * worker-start, worker-stop, and isolation events on this node.
	 *
	 * @param l the listener to add; must not be {@code null}
	 */
	public synchronized void addActivityListener(ActivityListener l) { this.listeners.add(l); }
	
	/**
	 * Tests wether a connection is maintained by this node that uses the specified
	 * NodeProxy object.
	 * 
	 * @param p  NodeProxy object to check for.
	 * @return  True if the NodeProxy is used, false otherwise.
	 */
	public boolean isConnected(NodeProxy p) {
		Iterator itr = this.peers.iterator();
		
		while (itr.hasNext()) {
			if (((Connection)itr.next()).getNodeProxy() == p) {
				return true;
			}
		}
		
		return false;
	}
	
	/**
	 * Adds the specified Connection object to the list stored by this node.
	 * 
	 * @param c  The Connection object to add.
	 * @return  True if the Connection object was added, false if it was rejected as a duplicate.
	 */
	public boolean connect(Connection c) {
		if (this.peers.size() >= this.maxPeers) return false;
		
		Iterator itr = this.peers.iterator();
		
		while (itr.hasNext()) {
			Connection pc = (Connection) itr.next();
			
			if (c.getRemoteNodeId() == pc.getRemoteNodeId() &&
					c.getNodeProxy() == pc.getNodeProxy()) return false;
		}
		
		c.start();
		this.peers.add(c);
		
		this.displayMessage("Established connection " + c);
		
		return true;
	}
	
	/**
	 * Removes the specified Connection object from the list of peers stored by this node.
	 * 
	 * @param c  The Connection object to disconnect from.
	 * @return  The number of connections dropped.
	 */
	public int disconnect(Connection c) {
		int i = 0;
		
		synchronized (this.peers) {
			Iterator itr = this.peers.iterator();
			
			while (itr.hasNext()) {
				if (itr.next() == c) {
					itr.remove();
					i++;
				}
			}
		}
		
		return i;
	}
	
	/**
	 * Removes all peer connections from this node that are connected using the specified NodeProxy object.
	 * 
	 * @param p  NodeProxy object to disconnect from.
	 * @return  The number of connections dropped.
	 */
	public int disconnect(NodeProxy p) {
		int i = 0;
		
		synchronized (this.peers) {
			Iterator itr = this.peers.iterator();
			
			while (itr.hasNext()) {
				if (((Connection)itr.next()).getNodeProxy() == p) {
					itr.remove();
					i++;
				}
			}
		}
		
		return i;
	}
	
	/**
	 * Returns the name of this node.
	 *
	 * @return Returns the name of this node.
	 */
	public String getName() { return name; }

	/**
	 * Sets the name of this node.
	 *
	 * @param name The new name for this node.
	 */
	public void setName(String name) { this.name = name; }

	/**
	 * Returns the unique ID number of this Node object.
	 *
	 * @return  The unique ID number of this Node object.
	 */
	public int getId() { return this.id; }

	/**
	 * Returns the {@link NodeGroup} object that is the parent for this Node object.
	 *
	 * @return  The NodeGroup object that is the parent for this Node object.
	 */
	public NodeGroup getParent() { return this.parent; }

	/**
	 * Returns an array of {@link Connection} objects that correspond to the peers
	 * stored by this Node object.
	 *
	 * @return  An array of Connection objects that correspond to the peers
	 *          stored by this Node object.
	 */
	public Connection[] getPeers() {
		synchronized (this.peers) {
			return (Connection[])this.peers.toArray(new Connection[0]);
		}
	}

	/**
	 * Returns an internal object by name.  Supported keys are:
	 * <ul>
	 *   <li>{@code "jobs"}      — the job queue ({@link List}&lt;{@link Job}&gt;)</li>
	 *   <li>{@code "failed"}    — the failed-job list ({@link List})</li>
	 *   <li>{@code "listeners"} — the activity-listener list ({@link List})</li>
	 *   <li>{@code "current"}   — the job currently being executed ({@link Job})</li>
	 *   <li>{@code "parent"}    — the parent {@link NodeGroup}</li>
	 *   <li>{@code "name"}      — the node name ({@link String})</li>
	 *   <li>{@code "thread"}    — the activity thread ({@link Thread})</li>
	 *   <li>{@code "worker"}    — the worker thread ({@link Thread})</li>
	 *   <li>{@code "isWorking"} — whether the worker is active ({@link Boolean})</li>
	 * </ul>
	 *
	 * @param key the name of the object to retrieve
	 * @return the corresponding internal object, or {@code null} if the key is unknown
	 */
	// TODO Add jobs, failed, listeners, current, parent,
	//      name, thread, worker, and isWorking object
	//      values to documentation.
	public Object getObject(String key) {
		if (key.equals("jobs")) {
			return this.jobs;
		} else if (key.equals("failed")) {
			return this.failedJobs;
		} else if (key.equals("listeners")) {
			return this.listeners;
		} else if (key.equals("current")) {
			return this.currentJob;
		} else if (key.equals("parent")) {
			return this.parent;
		} else if (key.equals("name")) {
			return this.name;
		} else if (key.equals("thread")) {
			return this.nodeThread;
		} else if (key.equals("worker")) {
			return this.worker;
		} else if (key.equals("isWorking")) {
			return Boolean.valueOf(this.working);
		} else {
			return null;
		}
	}
	
	/**
	 * Returns the maximum number of peers that this Node object will maintain connections for.
	 *
	 * @return  The maximum number of peers that this Node object will maintain connections for.
	 */
	public int getMaxPeers() { return this.maxPeers; }
	
	/**
	 * Sets the minimum number of jobs that should remain in the queue before
	 * relay is considered.  Jobs will not be forwarded to peers when the queue
	 * size is at or below this threshold.
	 *
	 * @param min the minimum job count; must be non-negative
	 */
	public void setMinJobs(int min) { this.minJobs = min; }

	/**
	 * Returns the minimum queue size below which relay to peers is suppressed.
	 *
	 * @return the minimum job count
	 */
	public int getMinJobs() { return this.minJobs; }
	
	/**
	 * Returns the maximum number of jobs that this Node object will keep in the queue.
	 *
	 * @return  The maximum number of jobs that this Node object will keep in the queue.
	 */
	public int getMaxJobs() { return this.maxJobs; }
	
	/**
	 * Sets the maximum number of jobs the queue may hold.  When the queue exceeds
	 * this limit the relay probability is doubled to encourage off-loading jobs to
	 * peers more aggressively.
	 *
	 * @param m the maximum job count; must be positive
	 */
	public void setMaxJobs(int m) { this.maxJobs = m; }

	/**
	 * Returns the maximum sleep-interval coefficient.  The effective maximum sleep
	 * is {@code minSleep * maxSleepC}.  Delegates to the parent {@link NodeGroup}
	 * when one is present so that all child nodes share the same cap.
	 *
	 * @return the maximum sleep coefficient
	 */
	public double getMaxSleepC() {
		if (getParent() != null) return getParent().getMaxSleepC();
		return maxSleepC;
	}

	/**
	 * Overrides the maximum sleep-interval coefficient for this node.
	 * Has no effect when a parent {@link NodeGroup} is present, because
	 * {@link #getMaxSleepC()} delegates to the parent in that case.
	 *
	 * @param msc the new maximum sleep coefficient
	 */
	public void setMaxSleepC(double msc) { this.maxSleepC = msc; }

	/**
	 * Sets the numerator coefficient of the activity-based sleep formula.
	 * Higher values cause the node to reduce its sleep interval more aggressively
	 * when the job queue grows.
	 *
	 * @param acs the activity sleep coefficient
	 */
	public void setActivitySleepC(double acs) { this.activitySleepC = acs; }

	/**
	 * Sets the contribution of the parent NodeGroup's peer-activity ratio to the
	 * sleep adjustment.  A value of {@code 0.0} disables the peer-activity influence.
	 *
	 * @param pacs the peer-activity sleep coefficient
	 */
	public void setPeerActivitySleepC(double pacs) { this.peerActivitySleepC = pacs; }

	/**
	 * Sets the probability that a relay attempt will route the job to the parent
	 * {@link NodeGroup} rather than to a random peer connection.
	 * Use values close to {@code 1.0} to strongly prefer parent relay,
	 * and {@code 0.0} to relay exclusively to peers.
	 *
	 * @param parp the parental relay probability, in [0.0, 1.0]
	 */
	public void setParentalRelayP(double parp) { this.parentalRelayP = parp; }

	/**
	 * Sets the coefficient that scales the relay probability contribution from
	 * peer connectivity.  When set to a positive value, a node with many peer
	 * connections will relay more frequently than a less-connected node.
	 *
	 * @param prc the peer relay coefficient
	 */
	public void setPeerRelayC(double prc) { this.peerRelayC = prc; }

	/**
	 * Sets the minimum job-queue fill ratio as a fraction of {@link #maxJobs}.
	 * Also resets the activity-sleep offset ({@code activitySleepO}) and
	 * the {@link #minJobs} threshold to be consistent with the new ratio.
	 *
	 * @param mjp the minimum job proportion, in (0.0, 1.0]
	 */
	public void setMinimumJobP(double mjp) {
		this.minJobP = mjp;
		this.activitySleepO = - this.minJobP;
		this.setMinJobs((int)(this.maxJobs * this.minJobP));
	}
	
	/**
	 * Sets the maximum number of failed jobs to store.
	 * These jobs will be reinitialized and run again during periods of inactivity.
	 *
	 * @param mfj  The maximum number of failed jobs to store.
	 */
	public void setMaxFailedJobs(int mfj) {
		this.maxFailedJobs = mfj;
		
		if (this.maxFailedJobs > 0 && this.failedJobs == null)
			this.failedJobs = new ArrayList();
	}
	
	/**
	 * Sets whether peers to relay should be chosen using weighted probability.
	 *
	 * @param w  True if peers to relay should be chosen using weighted probability.
	 */
	public void setWeightPeers(boolean w) { this.weightPeers = w; }

	/**
	 * Returns the connectivity rating as [peers] / [max peers].
	 *
	 * @return  [peers] / [max peers].
	 */
	public double getConnectivityRating() {
		return ((double)this.peers.size()) / ((double)this.maxPeers);
	}

	/**
	 * Returns the activity rating as {@code 1.0 + ([jobs in queue] - [min jobs]) / [max jobs]}.
	 *
	 * @return  1.0 + ([jobs in queue] - [min jobs]) / [max jobs].
	 */
	public double getActivityRating() {
		return 1 + (this.jobs.size() - this.minJobs) / (this.activityC * this.maxJobs);
	}
	
	/**
	 * Returns the number of jobs that have been completed by this node.
	 *
	 * @return  The number of jobs that have been completed by this node.
	 */
	public int getCompletedJobCount() { return this.totalJobs; }

	/**
	 * Returns the number of jobs this node's worker thread failed to complete.
	 *
	 * @return  The count of jobs that ended in an error.
	 */
	public int getErrorJobCount() { return this.totalErrJobs; }

	/**
	 * Returns the number of jobs this node has relayed to peers or its parent.
	 *
	 * @return  The count of jobs relayed away from this node.
	 */
	public int getRelayedJobCount() { return this.totalRelay; }

	/**
	 * Returns the time that this node has spent working in milliseconds.
	 *
	 * @return  The time that this node has spent working in msecs.
	 */
	public double getTimeWorked() { return this.totalWorkTime; }

	/**
	 * Returns the time that this node has spent communicating in milliseconds.
	 *
	 * @return  The time that this node has spent communicating in msecs.
	 */
	public double getTimeCommunicated() { return this.totalComTime; }

	/**
	 * Returns the {@link RSSFeed} object stored by this node for logging.
	 *
	 * @return  The RSSFeed object stored by this node for logging.
	 */
	public RSSFeed getLog() { return this.log; }

	/**
	 * Returns a named thread for parallelizing work by {@link Job}s of this {@link Node}.
	 *
	 * @return  A named thread for parallelizing work by {@link Job}s of this {@link Node}.
	 */
	@Override
	public Thread newThread(Runnable r) {
		return new Thread(r, getName() + " Parallelism Thread " + (threadCount++));
	}

	/**
	 * Returns true if this node is currently working on a job.
	 *
	 * @return  True if this node is currently working on a job, false otherwise.
	 */
	public boolean isWorking() {
		if (this.worker == null || !this.worker.isAlive())
			return false;
		else
			return this.working;
	}
	
	/**
	 * Adds the specified job to the queue stored by this node. If this node
	 * is not currently working, this method will start the worker thread.
	 *
	 * @param j  Job to be added.
	 * @return  The index in the queue of the job added.
	 */
	public int addJob(Job j) {
		int id = -1;

		synchronized (this.jobs) {
			if (j == null) {
				this.displayMessage("Rejecting null job.");
				return -1;
			} else if (this.jobs.contains(j)) {
				this.displayMessage("Rejecting duplicate job " + j.getTaskId() + "--" + j);
				return -1;
			}

			if (this.jobs.add(j))
				id = this.jobs.size() - 1;
			else
				return id;

			this.jobs.notifyAll();
		}

		startWorkerIfIdle();

		if (this.parent != null) this.parent.addCachedTask(j.getTaskString());

		return id;
	}

	/**
	 * Starts this node's worker thread when it exists, is idle, and this is not a
	 * relay node. Shared by {@link #addJob(Job)} and {@link #requeueJobAtHead(Job)}
	 * so a job that arrives on an idle worker — whether freshly queued or returned
	 * after a failed relay — is executed rather than left for the next idle poll.
	 */
	private void startWorkerIfIdle() {
		if (this.worker != null && !"relay".equals(labels.get("role"))) {
			synchronized (this.worker) {
				if (!this.working && !this.worker.isAlive()) this.worker.start();
			}
		}
	}

	/**
	 * Returns a job to the head of this node's queue after a relay hand-off
	 * failed, so the next relay iteration or this node's own worker picks it up
	 * instead of the job being lost. Wakes an idle worker exactly as
	 * {@link #addJob(Job)} does.
	 *
	 * @param j the job to requeue; ignored when {@code null}
	 */
	private void requeueJobAtHead(Job j) {
		if (j == null) return;
		synchronized (this.jobs) {
			this.jobs.add(0, j);
			this.jobs.notifyAll();
		}
		startWorkerIfIdle();
	}

	/**
	 * Relays the next queued job to {@code c}, removing it from the queue only
	 * once the peer has provably accepted it: the job is taken, sent, and — if
	 * the send throws — returned to the head of the queue by
	 * {@link #requeueJobAtHead(Job)} so a failed hand-off never loses it. A
	 * {@link SocketException} additionally drops the now-broken peer. Because the
	 * relay loop re-reads the queue each iteration, a requeued job is retried on a
	 * later pass or executed by this node's worker rather than vanishing when a
	 * peer goes away.
	 *
	 * @param c the peer connection to relay the next job to
	 * @return {@code true} if a job was handed to the peer; {@code false} when the
	 *         queue was empty or the send failed and the job was requeued
	 */
	boolean relayJobToPeer(Connection c) {
		Job j = this.nextJob();
		if (j == null) return false;

		String id = j.getTaskId();
		String label = id != null ? id : j.getClass().getSimpleName();
		this.displayMessage("Relaying job " + label + " to peer " + c);
		NodeProxy peer = c.getNodeProxy();

		try {
			c.sendJob(j);
		} catch (SocketException se) {
			warn("Node " + this.id + ": " + se.getMessage());
			this.peers.remove(c);
			this.displayMessage("Dropped peer " + c + "; requeued job " + label);
			requeueJobAtHead(j);
			return false;
		} catch (IOException ioe) {
			warn("Node " + this.id + ": " + ioe);
			requeueJobAtHead(j);
			return false;
		}

		if (this.parent != null) this.parent.getHandOffs().record(id, peer, Instant.now());
		this.totalRelay++;
		if (totalRelay % 20 == 0) this.displayMessage("Relayed 20 jobs.");
		else if (totalRelay == 1) this.displayMessage("Relayed first job.");
		return true;
	}
	
	/**
	 * Blocks the idle worker thread until {@link #addJob(Job)} queues a job, or
	 * until {@link #IDLE_POLL_MILLIS} elapses so that failed jobs are still
	 * retried during inactivity. A fixed sleep here would leave a job that
	 * arrives while the worker is idle unexecuted for up to the full interval.
	 */
	private void awaitJob() {
		synchronized (this.jobs) {
			if (!this.jobs.isEmpty()) return;

			try {
				this.jobs.wait(IDLE_POLL_MILLIS);
			} catch (InterruptedException ie) {
				warn("Node " + this.id + ": " + ie);
			}
		}
	}

	/**
	 * Adds a job to the list of failed jobs to be retried during inactivity.
	 * The String value will be converted to a Job instance using the
	 * Server.instantiateJobClass method.
	 * 
	 * @param jobData  String containing the encoded job.
	 * @return  The number of failed jobs stored by this node. -1 if this node
	 *          does not store failed jobs.
	 */
	protected synchronized int addFailedJob(String jobData) {
		if (this.failedJobs == null) {
			return -1;
		} else {
			this.failedJobs.add(jobData);
			int s = this.failedJobs.size();
			if (s > this.maxFailedJobs) this.failedJobs.remove(s - 1);
			return this.failedJobs.size();
		}
	}
	
	/**
	 * Returns the next job in the queue stored by this Node, or a failed job if
	 * the queue is empty and failed jobs are available.
	 *
	 * @return  Next job in the queue stored by this Node. If this node maintains
	 *          a list of failed jobs and there are no jobs left in the queue, the
	 *          last failed job will be instantiated (using Server.instantiateJobClass)
	 *          and returned by this method.
	 */
	public Job nextJob() {
		synchronized (this.jobs) {
			if (this.jobs.size() > 0)
				return prepareJob(this.jobs.remove(0));
		}
		
		if (this.failedJobs == null) return null;
		
		synchronized (this.failedJobs) {
			if (this.failedJobs.size() > 0)
				return prepareJob(Server.instantiateJobClass((String) this.failedJobs.remove(0)));
		}
		
		return null;
	}

	/**
	 * Prepares a job for execution by wiring it to the current {@link OutputServer}.
	 * This must be called on every job before it is handed to the worker thread or
	 * returned to any caller.
	 *
	 * @param j the job to prepare; must not be {@code null}
	 * @return the same job instance after configuration
	 */
	private Job prepareJob(Job j) {
		j.setOutputConsumer(OutputServer.getCurrentServer());
		return j;
	}
	
	/**
	 * Returns the {@link Job} currently being executed by the worker thread,
	 * or {@code null} if the worker is idle.
	 *
	 * @return the active job, or {@code null}
	 */
	public Job getCurrentJob() { return this.currentJob; }

	/**
	 * Returns whether a job with the given task id is currently queued on this
	 * node, waiting to be executed or relayed. Lets the controller tell a job it
	 * still physically holds from one it has already handed to a peer.
	 *
	 * @param taskId the task id to look for; {@code null} matches nothing
	 * @return {@code true} if such a job is in this node's queue
	 */
	public boolean hasJob(String taskId) {
		if (taskId == null) return false;
		synchronized (this.jobs) {
			for (Job j : this.jobs) {
				if (taskId.equals(j.getTaskId())) return true;
			}
		}
		return false;
	}

	/**
	 * Adds the task id of every job this node holds — queued, or running on its worker — to
	 * {@code ids}, so its group can report which jobs it holds.
	 *
	 * @param ids  receives the task ids; a job without one is skipped
	 */
	public void appendHeldTaskIds(Set<String> ids) {
		synchronized (this.jobs) {
			for (Job j : this.jobs) {
				if (j.getTaskId() != null) ids.add(j.getTaskId());
			}
		}
		Job running = this.currentJob;
		if (running != null && running.getTaskId() != null) ids.add(running.getTaskId());
	}

	/**
	 * Removes all queued jobs with the specified task ID from this node's queue
	 * and broadcasts a {@link Message#Kill} message to all peer connections,
	 * propagating the kill signal through the network up to {@code relay} hops.
	 *
	 * @param task  the task ID string of the jobs to cancel
	 * @param relay the number of additional hops to relay the kill signal
	 */
	public void sendKill(String task, int relay) {
		synchronized (this.jobs) {
			this.jobs.removeIf(o -> o.getTaskId().equals(task));
		}
		
		Connection[] p = this.getPeers();
		
		try {
			Message msg = new Message(Message.Kill, this.id);
			msg.setString(task + JobFactory.ENTRY_SEPARATOR + relay);

			for (Connection connection : p) connection.sendMessage(msg);
		} catch (IOException ioe) {
			this.displayMessage("IO error sending kill signal (" + ioe.getMessage() + ")");
		}
	}
	
	/**
	 * Returns a {@link Connection} object randomly selected from the peer connections
	 * maintained by this node. If peer weighting is enabled, the selection favours
	 * the least busy peer based on the activity rating reported by the remote node group.
	 *
	 * @return  A Connection object randomly selected from the peer connections
	 *          maintained by this node. The selection will be weighted based on
	 *          the activity rating reported by the remote node group for each
	 *          connection. The least busy peer is the most likely to be returned,
	 *          assuming that the activity rating reported is less than 1. If all
	 *          connection report activity ratings greater than 1, a connection
	 *          will be selected randomly without weighting.
	 */
	public Connection getRandomPeer() {
		if (this.peers == null || this.peers.size() <= 0) return null;
		
		Connection[] c = (Connection[]) this.peers.toArray(new Connection[0]);
		int index = -1;
		
		double r = Math.random();
		
		if (this.weightPeers) {
			double[] w = new double[c.length];
			double sum = 0.0;
			
			for (int i = 0; i < c.length; i++) {
				w[i] = Math.max(0, 1 - c[i].getActivityRating());
				sum += w[i];
			}
			
			double t = 0.0;
			
			for (int i = 0; i < w.length; i++) {
				w[i] = w[i] / sum;
				t += w[i];
				
				if (r < t) {
					if (this.verbose || this.parent.verbose)
						this.displayMessage("Selected " + i + " = " + c[i] +
											" with weight " + w[i] + " (" +
											r + ", " + t + ")");
					
					return c[i];
				}
			}
			
			index = (int) (r * c.length);
			
			if (this.verbose || this.parent.verbose)
				this.displayMessage("Selected " + index + " = " + c[index] +
									" with sum = " + sum + " (" + r + ")");
		} else {
			index = (int) (r * c.length);
			
			if (this.verbose || this.parent.verbose)
				this.displayMessage("Randomly selected " + index + " = " +
									c[index] + " (" + r + ")");
		}
		
		if (index >= 0)
			return c[index];
		else
			return null;
	}
	
	/**
	 * Sets the time waited between attempts to work and/or connect by this node.
	 * 
	 * @param millis  Sleep time in milliseconds.
	 */
	public void setSleep(int millis) {
		this.sleep = (int) Math.max(this.minSleep, millis);
		double max = this.minSleep * getMaxSleepC();
		if (this.sleep > max) this.sleep = (int) max;
		
		if (this.verbose)
			log(this + ": Sleep = " + this.sleep);
	}
	
	/**
	 * Returns the current sleep interval used between activity-thread iterations.
	 *
	 * @return sleep duration in milliseconds
	 */
	public int getSleep() { return this.sleep; }
	
	/**
	 * Sets the probability that a connection will be requested during an iteration.
	 * This probability is multiplied by 1 - (peers / maxPeers) at run time.
	 * 
	 * @param p  Value between 0.0 and 1.0, with 1.0 corresponding to attempting connection every iteration.
	 */
	public void setConnectProbability(double p) { this.connect = p; }
	
	/**
	 * Returns a value between 0.0 and 1.0 corresponding to the probability that a connection
	 * is requested during each iteration.
	 *
	 * @return  A value between 0.0 and 1.0 corresponding to the probability that a connection is requested
	 *          during each iteration.
	 */
	public double getConnectProbability() { return this.connect; }
	
	/**
	 * Sets the probability that a job will be relayed during an iteration.
	 * If the job queue is full this probability is doubled.
	 * 
	 * @param p  Value between 0.0 and 1.0, with 1.0 corresponding to relaying every iteration.
	 */
	public void setRelayProbability(double p) { this.relay = p; }
	
	/**
	 * Returns a value between 0.0 and 1.0 corresponding to the probability that a job is
	 * relayed during each iteration.
	 *
	 * @return  A value between 0.0 and 1.0 corresponding to the probability that a job is relayed
	 *          during each iteration.
	 */
	public double getRelayProbability() { return this.relay; }
	
	/**
	 * Returns the {@link JobFactory} object stored by the parent of this node.
	 *
	 * @return  The JobFactory object stored by the parent of this node.
	 */
	public JobFactory getJobFactory() { return this.parent.getJobFactory(); }
	
	/**
	 * Displays the status specified message.
	 * 
	 * @param message  Message to display.
	 * @param image  URL of image.
	 */
	protected void displayMessage(String message, String image) {
		String s = Instant.now() + " [" + this + "]: " + message;
		
		this.lastMessage = s;
		
		log(s);

		if (this.log != null) {
			StringBuilder b = new StringBuilder();

			b.append(RSSFeed.startHtml);
			b.append("<h1>");
			b.append(this);
			b.append("</h1>");
			b.append("<br>\n");
			b.append("<h2>");
			b.append(message);
			b.append("</h2>");
			
			if (this.verboseNews) {
				b.append("<br>\n");
				b.append(this.getStatus("<br>\n"));
			}
			
			b.append(RSSFeed.endHtml);
			
			RSSFeed.Item item = new RSSFeed.Item(this.name, b.toString());
			item.setImage(image);
			
			this.log.postItem(item);
		}
		
		if (this.label != null) {
			this.label.setText("  " + s);
		}
	}
	
	/**
	 * Displays the specified status message.
	 * 
	 * @param message  Message to display.
	 */
	protected void displayMessage(String message) {
		this.displayMessage(message, null);
	}
	
	/**
	 * Clears the last message displayed.
	 */
	protected void clearMessage() {
		if (this.lastMessage == null) return;
		
		if (this.label != null && this.label.getText().endsWith(this.lastMessage))
			this.label.setText("  Status: Waiting...");
	}
	
	/**
	 * Sets the component which will display the last status message printed by this node.
	 * 
	 * @param label  JLabel component to display status messages.
	 */
	public void setStatusLabel(JLabel label) { this.label = label; }
	
	/**
	 * Prints the status of this network node to standard out.
	 */
	public void printStatus() { this.printStatus(System.out); }
	
	/**
	 * Prints the status of this network node using the specified PrintStream object.
	 * 
	 * @param out  PrintStream to use.
	 */
	public void printStatus(PrintStream out) {
		out.println(this.getStatus("<br>\n"));
	}
	
	/**
	 * Builds an HTML status report for this node, using {@code nl} as the
	 * line-break separator between sections (e.g. {@code "<br>\n"} for HTML or
	 * {@code "\n"} for plain text).  The report includes uptime fractions,
	 * job counts, communication time, peer list, and mini strip-chart graphs
	 * for relay and connect probabilities.
	 *
	 * @param nl the newline/separator string to use between status lines
	 * @return the HTML status string
	 */
	public String getStatus(String nl) {
		return this.statusRenderer.getStatus(nl);
	}
	
	/**
	 * Writes the RSS log maintained by this node to the file at {@link #rssfile},
	 * trimming entries older than {@code ttl} items.  Does nothing if either
	 * {@code rssfile} or {@code log} is {@code null}.
	 *
	 * @param ttl the maximum number of RSS items to retain in the output file
	 */
	public void writeLogFile(int ttl) {
		if (this.rssfile == null || this.log == null) return;
		
		try (PrintStream p = new PrintStream(new FileOutputStream(this.rssfile))) {
			this.log.write(p, ttl);
			
			p.flush();
		} catch (FileNotFoundException fnf) {
			warn(fnf.getMessage(), fnf);
		}
	}
	
	/**
	 * Performs one activity-thread iteration for the given node: adjusts its sleep
	 * interval based on queue activity (or keeps it at {@link #minSleep} for relay
	 * nodes), then notifies all registered {@link ActivityListener}s.
	 * <p>
	 * Relay nodes are exempted from the activity-based sleep adjustment because
	 * they never execute jobs; applying the formula would cause sleep to grow
	 * unboundedly and slow down relay throughput.
	 * </p>
	 *
	 * @param n the node whose iteration is being performed; typically {@code this}
	 */
	public void iteration(Node n) {
		// Relay nodes should not adapt their sleep based on job
		// activity — they never execute jobs, so the activity
		// rating is meaningless and would cause sleep to grow
		// unboundedly. Keep sleep at minSleep for fast relay.
		if ("relay".equals(n.labels.get("role"))) {
			n.setSleep((int) n.minSleep);
		} else {
			double a = n.getActivityRating();
			double s = n.getSleep() * (
						(this.activitySleepC / (a + this.activitySleepO)) -
						(this.peerActivitySleepC *
						(Math.max(1.0 - n.getParent().getPeerActivityRatio(), 0.0)))
						);
			n.setSleep((int) s);
		}

		synchronized (this.listeners) {
			Iterator itr = this.listeners.iterator();
			while (itr.hasNext()) ((ActivityListener)itr.next()).iteration(this);
		}
	}

	/**
	 * Applies {@code action} to every registered {@link ActivityListener} and
	 * optionally to the parent {@link NodeGroup} (which also implements
	 * {@link ActivityListener}).  Callers hold no lock before this call;
	 * synchronization on {@link #listeners} is acquired inside.
	 *
	 * @param action   the notification to deliver to each listener
	 * @param notifyParent whether to also notify the parent group
	 */
	private void notifyListeners(Consumer<ActivityListener> action,
								 boolean notifyParent) {
		synchronized (this.listeners) {
			Iterator itr = this.listeners.iterator();
			while (itr.hasNext()) action.accept((ActivityListener) itr.next());
			if (notifyParent && this.parent != null) action.accept(this.parent);
		}
	}

	/** Notifies all {@link ActivityListener}s that the worker thread has started. */
	public void startedWorking() { notifyListeners(ActivityListener::startedWorking, true); }

	/** Notifies all {@link ActivityListener}s that the worker thread has stopped. */
	public void stoppedWorking() { notifyListeners(ActivityListener::stoppedWorking, true); }

	/** Notifies all {@link ActivityListener}s that this node has become isolated. */
	public void becameIsolated() { notifyListeners(ActivityListener::becameIsolated, true); }
	
	/**
	 * Entry point for the activity thread.  On each iteration the thread:
	 * <ol>
	 *   <li>Calls {@link #iteration(Node)} to adjust sleep and notify listeners.</li>
	 *   <li>Sleeps for the computed interval (plus a parental contribution).</li>
	 *   <li>Probabilistically attempts to establish a new peer {@link Connection}
	 *       via the parent {@link NodeGroup}.</li>
	 *   <li>Probabilistically relays a job — either to a randomly selected peer
	 *       or to the parent {@link NodeGroup}, depending on {@link #parentalRelayP}
	 *       and peer availability.  Relay nodes always relay when jobs are present;
	 *       worker nodes relay only when the queue exceeds {@link #minJobs}.</li>
	 * </ol>
	 * The loop exits when {@link #stop()} has been called.
	 */
	@Override
	public void run() {
		while (!this.stop) {
			this.iteration(this);
			
			try {
				int s = this.sleep;
				if (this.parent != null) s += (int)(this.parent.getSleep() * this.parentalSleepP);
				
				Thread.sleep(s);
			} catch (InterruptedException ie) {
				if (this.stop) break;
				warn("Node " + id + ": " + ie);
			}
			
			long start = System.currentTimeMillis();
			
			double r = this.connect * (1.0 - ((double)this.peers.size()) / this.maxPeers);

			this.statusRenderer.recordConnectSample(r);

			if (this.parent != null && this.peers.size() < this.maxPeers && Math.random() < r) {
				Connection c = this.parent.getConnection(this.id);
				
				if (c != null) this.connect(c);
			}
			
			r = 0.0;

			int js = this.jobs.size();
			boolean isRelay = "relay".equals(labels.get("role"));

			if (isRelay) {
				// Relay nodes always relay when jobs are present
				r = js > 0 ? 1.0 : 0.0;
			} else {
				if (js > this.minJobs)
					r = this.relay;
				else if (js > this.maxJobs)
					r = this.relay * 2.0;

				r *= ((double) js) / (this.maxJobs - 1.0);
				r += this.peerRelayC * (((double) this.peers.size()) / this.maxPeers);
			}

			this.statusRenderer.recordRelaySample(r);

			// Worker nodes should only relay when currently executing a job
			// (so they have a genuine backlog) or when the queue has more
			// jobs than a single worker thread can immediately absorb (> 1).
			// This prevents eager relay-back to the controller by idle workers
			// that received a job before their worker thread had a chance to run.
			boolean shouldRelay = isRelay ? js > 0
					: (js > this.minJobs && (this.working || js > 1));
			r: if (shouldRelay && Math.random() < r) {
				Connection c;

				if (Math.random() < this.parentalRelayP ||
					(c = this.getRandomPeer()) == null) {
					if (this.parent != null) {
						Job j = this.nextJob();
						if (j == null) break r;
						this.displayMessage("Relaying job " + j
							+ " to parent NodeGroup");
						this.parent.addJob(j);
						break r;
					} else {
						this.displayMessage("No parent and no peers"
							+ " -- cannot relay");
					}
				} else {
					if (relayJobToPeer(c)) break r;
				}
			}
			
			long end = System.currentTimeMillis();
			long tot = end - start;
			this.totalComTime += tot;
		}
	}
	
	/**
	 * Returns a String containing the number of peer connections and jobs queued by this network node.
	 *
	 * @return  A String containing the number of peer connections and jobs queued by this network node.
	 */
	@Override
	public String toString() {
		return "Network Node " + this.id + " -- " +
				this.peers.size() + "(" + this.maxPeers + ")" + " peers  " +
				this.jobs.size() + "(" + this.maxJobs + ")" + " jobs in queue";
	}
}
