/*
 * =========================================================================================
 * Copyright © 2017,2018 Workday, Inc.
 * Copyright © 2013-2017 the kamon project <http://kamon.io/>
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 * =========================================================================================
 */
package com.github.pjfanning.micrometer.pekko

import scala.collection.concurrent.TrieMap
import scala.util.control.NonFatal

import io.micrometer.core.instrument.{ImmutableTag, Tag}
import org.slf4j.LoggerFactory

object ActorMetrics {
  val Path = "path"
  val System = "system"
  val Dispatcher = "dispatcher"
  val ActorClass = "class"

  /** The value of a tag that is not known, as when the metrics are asked for by entity alone. */
  val Unknown = "unknown"

  private val logger = LoggerFactory.getLogger(ActorMetrics.getClass)
  private val map = TrieMap[Entity, ActorMetrics]()

  def metricsFor(e: Entity): Option[ActorMetrics] = {
    try {
      Some(map.getOrElseUpdate(e, new ActorMetrics(e)))
    } catch {
      case NonFatal(t) => {
        logger.warn("Issue with getOrElseUpdate (failing over to simple get)", t)
        map.get(e)
      }
    }
  }

  /**
   * The metrics of an actor whose dispatcher and class are known. They only matter when
   * `micrometer.pekko.metric.identity-style` is `tags`. An actor that takes over a path from one with a
   * different dispatcher or class then gets metrics of its own.
   */
  def metricsFor(e: Entity, dispatcher: String, actorClass: String): Option[ActorMetrics] = {
    try {
      val existing = map.getOrElseUpdate(e, new ActorMetrics(e, dispatcher, actorClass))
      if (existing.tags == tagsFor(e, dispatcher, actorClass)) {
        Some(existing)
      } else {
        val replacement = new ActorMetrics(e, dispatcher, actorClass)
        map.put(e, replacement)
        Some(replacement)
      }
    } catch {
      case NonFatal(t) => {
        logger.warn("Issue with getOrElseUpdate (failing over to simple get)", t)
        map.get(e)
      }
    }
  }

  def hasMetricsFor(e: Entity): Boolean = map.contains(e)

  /**
   * Takes the meters of a stopped actor out of the registry, so that the next actor at the same path starts
   * with new ones. The entity is only forgotten if these are still its metrics.
   */
  def remove(e: Entity, metrics: ActorMetrics): Unit = {
    map.remove(e, metrics)
    metrics.removeMeters()
  }

  private[pekko] def tagsFor(e: Entity, dispatcher: String, actorClass: String): Seq[Tag] = {
    if (MetricsConfig.identifyByTags) {
      EntityTags.pathAndSystem(e, Path, System) ++ Seq(
        new ImmutableTag(Dispatcher, dispatcher),
        new ImmutableTag(ActorClass, actorClass))
    } else {
      Seq.empty
    }
  }

  private[pekko] def getMap(): Map[Entity, ActorMetrics] = map.toMap
  private[pekko] def clear(): Unit = map.clear()
}

/**
 * With the default `micrometer.pekko.metric.identity-style = "name"`, every metric carries the actor's
 * path in its name and has no tags. With `tags`, the names are fixed and the actor is identified by the
 * `path`, `system`, `dispatcher` and `class` tags.
 */
class ActorMetrics(entity: Entity, dispatcher: String, actorClass: String) {
  def this(entity: Entity) = this(entity, ActorMetrics.Unknown, ActorMetrics.Unknown)

  import PekkoMetricRegistry._
  val actorName = metricFriendlyActorName(entity.name)
  val tags: Seq[Tag] = ActorMetrics.tagsFor(entity, dispatcher, actorClass)
  private def metricName(name: String): String = EntityTags.metricName(name, actorName)

  val mailboxSize = gauge(metricName("pekko_actor_mailbox_size"), tags)
  val stashSize = gauge(metricName("pekko_actor_stash_size"), tags)
  val processingTime = timer(metricName("pekko_actor_processing_time"), tags)
  val timeInMailbox = timer(metricName("pekko_actor_time_in_mailbox"), tags)
  val messages = counter(metricName("pekko_actor_message_count"), tags)
  val errors = counter(metricName("pekko_actor_error_count"), tags)
  val restarts = counter(metricName("pekko_actor_restart_count"), tags)
  val systemMessages = counter(metricName("pekko_actor_system_message_count"), tags)
  // read straight off the mailbox rather than derived from send/handle events, so it is registered
  // against a live cell by the instrumentation rather than created here
  val mailboxNumberOfMessagesName = metricName("pekko_actor_mailbox_number_of_messages")

  // A meter that has been removed still accepts recordings, they just go nowhere, so an actor that is still
  // handling a message as it stops does no harm.
  private[pekko] def removeMeters(): Unit = {
    Seq(mailboxSize, stashSize).foreach(removeGauge)
    Seq(processingTime.timer, timeInMailbox.timer, messages, errors, restarts, systemMessages)
      .foreach(meter => getRegistry.remove(meter))
  }
}
