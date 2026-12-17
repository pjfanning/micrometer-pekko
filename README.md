![Build Status](https://github.com/pjfanning/micrometer-pekko/actions/workflows/ci.yml/badge.svg?branch=main)
[![Maven Central](https://maven-badges.sml.io/sonatype-central/com.github.pjfanning/micrometer-pekko_2.13/badge.svg)](https://maven-badges.sml.io/sonatype-central/com.github.pjfanning/micrometer-pekko_2.13)
<!---
[![codecov.io](https://codecov.io/gh/kontainers/micrometer-akka/coverage.svg?branch=main)](https://codecov.io/gh/kontainers/micrometer-akka/branch/main)
--->
# micrometer-pekko

This project is a fork of an early version of [Kamon-Akka](https://kamon.io/docs/latest/instrumentation/akka/). The Kamon team have done a great job and if you are just experimenting with metrics collection, then their tools and documentation are a great starting point. 
This fork produces metrics in [Micrometer](http://micrometer.io/) format.

These are 3 previous iterations of this library:
* [pjfanning/micrometer-akka](https://github.com/pjfanning/micrometer-akka)
* [Kontainers/micrometer-akka](https://github.com/Kontainers/micrometer-akka)
* [Prometheus-Akka](https://github.com/Workday/prometheus-akka)

```sbt
"com.github.pjfanning" %% "micrometer-pekko" % "0.20.0"
```

There is a sample project at https://github.com/pjfanning/micrometer-pekko-sample.

## Usage

To enable monitoring, include the appropriate jar as a dependency and include the following Java runtime flag in your Java startup command (aspectjweaver is a transitive dependency of micrometer-pekko):

-javaagent:/path/to/aspectjweaver-1.9.25.1.jar

You will also need to set up the Micrometer Meter Registry.

com.github.pjfanning.micrometer.pekko.PekkoMetricRegistry#setRegistry ([example](https://github.com/pjfanning/micrometer-pekko-sample/blob/main/src/main/scala/com/example/pekko/Main.scala))

## Configuration

The metrics are configured using [application.conf](https://github.com/typesafehub/config) files. There is a default [reference.conf](https://github.com/pjfanning/micrometer-pekko/blob/main/src/main/resources/reference.conf) that enables only some metrics.

### Metrics

#### Dispatcher

- differs a little between ForkJoin dispatchers and ThreadPool dispatchers
- ForkJoin: parallelism, activeThreadCount, runningThreadCount, queuedSubmissionCount, queuedTaskCountGauge stealCount
- ThreadPool: activeThreadCount, corePoolSize, currentPoolSize, largestPoolSize, maxPoolSize, completedTaskCount, totalTaskCount, rejectedTaskCount
- inhabitants (how many actors are attached to the dispatcher), for both executor types
- timeInMailbox, aggregated over every actor on the dispatcher rather than only the tracked ones, which answers which dispatcher is starved. Off by default: it is a timer recording on every message. Enable with `micrometer.pekko.dispatcher.time-in-mailbox.enabled = true`

The `rejectedTaskCount` counter wraps the pool's own `RejectedExecutionHandler` and delegates to it, so the
rejection policy is unchanged. It is only registered for the default `executor-service.style = "internal"`.

#### Persistence

- One metric per actor system. Persistence ids are usually per entity, so tagging by them would put
  unbounded cardinality into the registry
- recoveryTime, recoveryFailureCount, persistCount, persistFailureCount, persistRejectedCount

Recovery is the slow part of a persistent actor's life, and until it finishes the actor is not serving
anything - none of the actor metrics show that. A rejected or failed persist is worse: the event the actor
thought it had recorded is not there. Add `pekko-persistence` to your own build; the aspects are inert
without it. Disable with `micrometer.pekko.persistence.enabled = false`.

#### Cluster

Opt in, and the only metrics here that are not driven by the java agent. Add `pekko-cluster` to your own
build and call this once, after the actor system is up:

```scala
com.github.pjfanning.micrometer.pekko.ClusterMetrics.monitor(system)
```

- memberCount, tagged by `status` (`joining`, `weaklyup`, `up`, `leaving`, `exiting`, `down`, `removed`).
  Statuses nobody is in are reported as zero rather than left unregistered
- unreachableMemberCount
- isLeader (1 when this node is the cluster leader)
- unreachableDataCenterCount (the data centres this node sees as unreachable)
- memberReachable, one per member, tagged by `member` (the member's address): 1 while this node sees it as
  reachable, 0 while it sees it as unreachable. This says which node is unreachable, where the count does not
- memberStatus, one per member, tagged by `member` and `status`: 1, for the status the member is in now; the
  gauge for its previous status is removed

The per member gauges are removed when the member is removed from the cluster, so the addresses of restarted
nodes do not pile up, and there are only as many as there are members. Turn them off with
`micrometer.pekko.cluster.member-metrics.enabled = false`.

These are gathered by subscribing to the cluster event stream rather than by weaving: `Cluster.subscribe` is
public API, so they do not depend on the internals of pekko-cluster. They cannot start themselves, because there
is no safe moment for the agent to call `Cluster(system)` on an actor system that may not be a cluster at all.

The pekko cluster modules (`org.apache.pekko.cluster..*`, including sharding, singleton, pub-sub and
distributed data) are woven like the rest of pekko. Versions up to 2.0.0 excluded them, to work around an
AspectJ 1.9.6 bug, [issue 84](https://github.com/kontainers/micrometer-akka/issues/84), that made the weaver fail
on `DDataShardCoordinator`. If you see the weaver report `trouble in` a cluster class, you can put the exclusion
back in an `aop.xml` of your own:

```xml
<aspectj>
  <weaver>
    <exclude within="org.apache.pekko.cluster..*"/>
  </weaver>
</aspectj>
```

The `pekko-cluster` dependency is `Provided`: nothing else in the library references `ClusterMetrics`, so
if you do not call it the class is never loaded and the dependency is not needed at runtime.

#### Serialization

- One metric per serializer, tagged by `serializer` (the serializer's class name) and `direction` (`serialize` or `deserialize`)
- time, payloadSizeBytes

Serialization happens between one actor sending a message and another receiving it, so its cost lands in
neither processingTime nor timeInMailbox. `Serializer.toBinary` and `fromBinary` are measured rather than
the `Serialization` API, because pekko-remote looks the serializer up and calls `toBinary` directly. Only
serializers whose classes are inside `org.apache.pekko` are woven, so serializers pekko ships are covered
but custom ones are not; the remote message metrics below cover those for remote traffic. Disable with
`micrometer.pekko.serialization.enabled = false`.

#### Remote Messages

- One metric per actor system, tagged by `actorSystem` and `direction` (`inbound` or `outbound`)
- messageSizeBytes (the serialized size of the whole message, including pekko's headers), serializationTime
  (the time taken to serialize an outbound message or deserialize an inbound one)

Measured by the Artery transport rather than by the serializer, so every remote message is covered, whatever
serializer it went through, though without saying which one. The agent adds a `RemoteInstrument` to Artery
itself, so nothing needs adding to `pekko.remote.artery.advanced.instruments`. Its identifier is 10; if
another instrument in use has that identifier, change it with `micrometer.pekko.remote.instrument-identifier`.
Classic remoting is not covered. Disable with `micrometer.pekko.remote.enabled = false`.

#### Actor System

- Actor Count
- Unhandled Message Count
- Dead Letter Count
- Dropped Message Count (`org.apache.pekko.actor.Dropped`, published when a message is discarded rather than delivered, eg. on mailbox overflow or typed/stream backpressure)
- Suppressed Dead Letter Count (`org.apache.pekko.actor.SuppressedDeadLetter`)
- Log Event Count, tagged by `level` (`error`, `warning`, `info`, `debug`)

The event based metrics in this section are all derived from the actor system's event stream and are only
collected when `micrometer.pekko.match.events` is enabled (it is on by default).

#### Actor

- One metric per actor instance, see [Identifying actors and routers](#identifying-actors-and-routers)
- mailboxSize (current size, derived from messages handed to the actor and handled by it), stashSize (current size), processingTime, timeInMailbox, message count, system message count, error count, restart count
- mailboxNumberOfMessages, read directly from the actor's mailbox rather than derived. Off by default: it is evaluated on every scrape and the default unbounded mailbox is backed by a `ConcurrentLinkedQueue`, whose `size()` walks the queue. Enable with `micrometer.pekko.mailbox.number-of-messages.enabled = true`

Typed actors report the same actor metrics as classic ones. Typed supervision handles a failure inside the
behavior, so it is counted when the typed supervisor handles it: every failure counts as an error, whatever the
supervisor does with it, and a restart (including restart with backoff) also counts as a restart. Stash size
follows a typed actor's `StashBuffer`. The stash drops to zero when a typed actor restarts, because the restarted
behavior starts with a new buffer and the old one's messages are dropped. A classic restart puts the stash back on
the mailbox instead. Both need `pekko-actor-typed` on the classpath, which any typed application already has.

Typed routers (`Routers.pool` and `Routers.group`) are typed actors rather than classic routers, so their routees
show up as ordinary actors rather than under the Actor Router metrics.

#### Actor Router

- One metric per router instance, summed across all routee actors, see [Identifying actors and routers](#identifying-actors-and-routers)
- routeeCount (current active routees), mailboxSize (current size, derived in the same way as an actor's and summed across the routees), stashSize (current size), routingTime, timeInMailbox, message count, system message count, error count, restart count

#### Identifying actors and routers

`micrometer.pekko.metric.identity-style` sets how the actor and actor router metrics identify the actor or router.

With the default, `name`, its path is part of the metric name and the metrics have no tags. The path is lower
cased, and `/` and any other character that is not valid in a metric name is replaced by `_`:

```
pekko_actor_processing_time_mysystem_user_orders
pekko_router_processing_time_mysystem_user_workers
```

With `tags`, the metric names are fixed and the actor or router is identified by tags, so that one metric can be
queried, aggregated and alerted on across actors:

```
pekko_actor_processing_time{path="MySystem/user/orders", system="MySystem", dispatcher="pekko.actor.default-dispatcher", class="com.example.Orders"}
pekko_router_processing_time{path="MySystem/user/workers", system="MySystem", dispatcher="pekko.actor.default-dispatcher", routerClass="org.apache.pekko.routing.RoundRobinPool", routeeClass="com.example.Worker"}
```

- `path` is the name of the actor system followed by the actor's path, unaltered. It is the same string that the
  `metric.filters` includes and excludes are matched against
- `system` is the name of the actor system
- `dispatcher` is the id of the dispatcher that the actor runs on. For a router it is the dispatcher of the router
  itself, whichever dispatcher its routees run on
- `class` is the actor's class. Every typed actor has the class of pekko's adapter,
  `org.apache.pekko.actor.typed.internal.adapter.ActorAdapter`
- `routerClass` is the class of the router's configuration and `routeeClass` the actor class of its routees. A
  group router routes to actors that were created elsewhere, so its `routeeClass` is `unknown`

Changing the style changes the names of these metrics, so dashboards and alerts that use them have to follow. The
other metrics are the same in both styles.

#### Removing the meters of stopped actors and routers

The meters of a tracked actor or router are removed from the registry when it stops:

- a stopped actor or router is no longer reported
- the next one at the same path starts from zero, which a Prometheus `rate()` sees as a counter reset
- a restart keeps the meters, because the actor has not stopped
- a router's meters go when the router itself stops, not when one of its routees does
- an actor that is created and stopped between two scrapes is never seen. Use an actor group for those
- the actor group and actor system metrics are shared and are never removed

Versions up to 2.0.0 left the meters in the registry for the life of the JVM: a stopped actor went on being
reported with the values it had when it stopped, and the next actor at the same path carried on from them. Set
`micrometer.pekko.metric.remove-on-stop = false` to keep that.

#### Actor Group

- Each actor group has its own include/exclude rules and you can define many groups with individual actors being allowed to be included in many groups - the metrics are summed across all actors in the group
- actorCount (current active actors), mailboxSize (current size), stashSize (current size), processingTime, timeInMailbox, message count, system message count, error count, restart count, lifetime (recorded when each actor stops)

#### Auto-grouping

Set `micrometer.pekko.auto-grouping.enabled = true` to put every actor that is neither tracked on its own
(`pekko-actor`) nor in one of the `pekko-actor-groups` in an actor group made for it, with the same metrics and
`groupName` tag as a configured group. The group is named after the actor's position in the actor tree, with each
level below the top one named by the actor's class rather than its name:

- a top level actor: `<system>/<name>`, e.g. `mysystem/orders`
- anything below: `<parent's group>/<simple class name>`, e.g. `mysystem/orders/Worker`

So all the `Worker` children of `/user/orders` share one group, however many there are and whatever they are
called, including anonymous ones (`$a`, `$b`, ...), and the number of groups is bounded by the number of actor
classes at each level.

- which actors are put in an auto group is decided by the `metric.filters.pekko-actor-auto-groups` filter, matched
  against the actor's path. It defaults to `*/user/**`
- routers and routees are left out: they have the router metrics
- every typed actor has the same actor class, pekko's `ActorAdapter`, so the typed children of one parent all share
  the group `<parent's group>/ActorAdapter`
- it is off by default: the group metrics are recorded on every message of every actor in an auto group, and each
  group is a new set of time series

## License

```
Copyright © 2017,2018 Workday, Inc.
Copyright © 2013-2017 the kamon project <http://kamon.io/>

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```
