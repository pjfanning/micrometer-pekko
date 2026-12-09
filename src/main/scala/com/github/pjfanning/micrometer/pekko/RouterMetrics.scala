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

object RouterMetrics {
  val Path = "path"
  val System = "system"
  val Dispatcher = "dispatcher"
  val RouterClass = "routerClass"
  val RouteeClass = "routeeClass"

  /** The value of a tag that is not known, as when the metrics are asked for by entity alone. */
  val Unknown = "unknown"

  private val logger = LoggerFactory.getLogger(RouterMetrics.getClass)
  private val map = TrieMap[Entity, RouterMetrics]()

  def metricsFor(e: Entity): Option[RouterMetrics] = {
    try {
      Some(map.getOrElseUpdate(e, new RouterMetrics(e)))
    } catch {
      case NonFatal(t) => {
        logger.warn("Issue with getOrElseUpdate (failing over to simple get)", t)
        map.get(e)
      }
    }
  }

  /**
   * The metrics of a router whose dispatcher and classes are known. They only matter when
   * `micrometer.pekko.metric.identity-style` is `tags`. A router that takes over a path from one with a
   * different dispatcher or different classes then gets metrics of its own.
   */
  def metricsFor(e: Entity, dispatcher: String, routerClass: String, routeeClass: String): Option[RouterMetrics] = {
    try {
      val existing = map.getOrElseUpdate(e, new RouterMetrics(e, dispatcher, routerClass, routeeClass))
      if (existing.tags == tagsFor(e, dispatcher, routerClass, routeeClass)) {
        Some(existing)
      } else {
        val replacement = new RouterMetrics(e, dispatcher, routerClass, routeeClass)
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
   * Takes the meters of a stopped router out of the registry, so that the next router at the same path
   * starts with new ones. The entity is only forgotten if these are still its metrics.
   */
  def remove(e: Entity, metrics: RouterMetrics): Unit = {
    map.remove(e, metrics)
    metrics.removeMeters()
  }

  private[pekko] def tagsFor(e: Entity, dispatcher: String, routerClass: String, routeeClass: String): Seq[Tag] = {
    if (MetricsConfig.identifyByTags) {
      EntityTags.pathAndSystem(e, Path, System) ++ Seq(
        new ImmutableTag(Dispatcher, dispatcher),
        new ImmutableTag(RouterClass, routerClass),
        new ImmutableTag(RouteeClass, routeeClass))
    } else {
      Seq.empty
    }
  }
}

/**
 * With the default `micrometer.pekko.metric.identity-style = "name"`, every metric carries the router's
 * path in its name and has no tags. With `tags`, the names are fixed and the router is identified by the
 * `path`, `system`, `dispatcher`, `routerClass` and `routeeClass` tags.
 */
class RouterMetrics(entity: Entity, dispatcher: String, routerClass: String, routeeClass: String) {
  def this(entity: Entity) = this(entity, RouterMetrics.Unknown, RouterMetrics.Unknown, RouterMetrics.Unknown)

  import com.github.pjfanning.micrometer.pekko.PekkoMetricRegistry._
  val actorName = metricFriendlyActorName(entity.name)
  val tags: Seq[Tag] = RouterMetrics.tagsFor(entity, dispatcher, routerClass, routeeClass)
  private def metricName(name: String): String = EntityTags.metricName(name, actorName)

  // derived in the same way as an actor's, and summed across the router's routees
  val mailboxSize = gauge(metricName("pekko_router_mailbox_size"), tags)
  val routeeCount = gauge(metricName("pekko_router_routee_count"), tags)
  val stashSize = gauge(metricName("pekko_router_stash_size"), tags)
  val routingTime = timer(metricName("pekko_router_routing_time"), tags)
  val processingTime = timer(metricName("pekko_router_processing_time"), tags)
  val timeInMailbox = timer(metricName("pekko_router_time_in_mailbox"), tags)
  val messages = counter(metricName("pekko_router_message_count"), tags)
  val errors = counter(metricName("pekko_router_error_count"), tags)
  val restarts = counter(metricName("pekko_router_restart_count"), tags)
  val systemMessages = counter(metricName("pekko_router_system_message_count"), tags)

  // A meter that has been removed still accepts recordings, they just go nowhere, so the routees that are
  // still stopping when the router's meters are removed do no harm.
  private[pekko] def removeMeters(): Unit = {
    Seq(mailboxSize, routeeCount, stashSize).foreach(removeGauge)
    Seq(routingTime.timer, processingTime.timer, timeInMailbox.timer, messages, errors, restarts, systemMessages)
      .foreach(meter => getRegistry.remove(meter))
  }
}
