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

import com.github.pjfanning.micrometer.pekko.impl.EntityFilter

import scala.collection.JavaConverters._
import scala.language.postfixOps
import com.typesafe.config.{Config, ConfigFactory}
import org.slf4j.LoggerFactory
import com.github.pjfanning.micrometer.pekko.impl.{EntityFilter, GlobPathFilter, RegexPathFilter}

object MetricsConfig {
  private val logger = LoggerFactory.getLogger(MetricsConfig.getClass)
  private val BaseConfig = "micrometer.pekko"
  private[pekko] val IdentityStyleName = "name"
  private[pekko] val IdentityStyleTags = "tags"
  val Dispatcher = "pekko-dispatcher"
  val Router = "pekko-router"
  val Actor = "pekko-actor"
  val ActorGroups = "pekko-actor-groups"
  val ActorAutoGroups = "pekko-actor-auto-groups"

  private val defaultConfig = ConfigFactory.defaultApplication().withFallback(ConfigFactory.defaultReferenceUnresolved())
  private val metricFiltersConfig = defaultConfig.getConfig(s"$BaseConfig.metric.filters")

  lazy val matchEvents: Boolean = defaultConfig.getBoolean(s"$BaseConfig.match.events")
  lazy val histogramBucketsEnabled: Boolean = defaultConfig.getBoolean(s"$BaseConfig.histogram.buckets.enabled")
  lazy val serializationEnabled: Boolean = defaultConfig.getBoolean(s"$BaseConfig.serialization.enabled")
  lazy val remoteEnabled: Boolean = defaultConfig.getBoolean(s"$BaseConfig.remote.enabled")
  lazy val remoteInstrumentIdentifier: Byte = {
    val path = s"$BaseConfig.remote.instrument-identifier"
    val identifier = defaultConfig.getInt(path)
    // read while the remote transport is starting, so an invalid value must not be allowed to fail that
    if (identifier >= 1 && identifier < 32) identifier.toByte
    else {
      logger.warn(s"$path is $identifier, but must be between 1 and 31. Using 10.")
      10.toByte
    }
  }
  lazy val persistenceEnabled: Boolean = defaultConfig.getBoolean(s"$BaseConfig.persistence.enabled")
  lazy val mailboxNumberOfMessagesEnabled: Boolean =
    defaultConfig.getBoolean(s"$BaseConfig.mailbox.number-of-messages.enabled")
  lazy val dispatcherTimeInMailboxEnabled: Boolean =
    defaultConfig.getBoolean(s"$BaseConfig.dispatcher.time-in-mailbox.enabled")
  lazy val clusterMemberMetricsEnabled: Boolean =
    defaultConfig.getBoolean(s"$BaseConfig.cluster.member-metrics.enabled")
  lazy val useMicrometerExecutorServiceMetrics: Boolean = {
    defaultConfig.getString(s"$BaseConfig.executor-service.style") == "core"
  }

  /**
   * Whether the per actor and per router metrics have a fixed name and identify the actor or router with
   * tags, rather than carrying its path in the metric name.
   */
  lazy val identifyByTags: Boolean = {
    val path = s"$BaseConfig.metric.identity-style"
    defaultConfig.getString(path) match {
      case IdentityStyleTags => true
      case IdentityStyleName => false
      case other =>
        // read while an actor is being created, so an unknown value must not be allowed to fail that
        logger.warn(s"""Unknown $path "$other", expected "$IdentityStyleName" or "$IdentityStyleTags". """ +
          s"""Using "$IdentityStyleName".""")
        false
    }
  }

  @volatile private var removeOnStopValue: Boolean = defaultConfig.getBoolean(s"$BaseConfig.metric.remove-on-stop")

  /**
   * Whether the meters of a tracked actor or router are taken out of the registry when it stops, rather
   * than left there for the next actor or router at the same path.
   */
  def removeOnStop: Boolean = removeOnStopValue

  // for the tests: the rest of the configuration is fixed for the life of the JVM
  private[pekko] def setRemoveOnStop(value: Boolean): Unit = removeOnStopValue = value

  @volatile private var autoGroupingEnabledValue: Boolean =
    defaultConfig.getBoolean(s"$BaseConfig.auto-grouping.enabled")

  /**
   * Whether an actor that is neither tracked on its own nor in a configured actor group is put in a group
   * made for it, named after its position in the actor tree, see `pekko-actor-auto-groups`.
   */
  def autoGroupingEnabled: Boolean = autoGroupingEnabledValue

  // for the tests: the rest of the configuration is fixed for the life of the JVM
  private[pekko] def setAutoGroupingEnabled(value: Boolean): Unit = autoGroupingEnabledValue = value

  implicit class Syntax(val config: Config) extends AnyVal {
    def firstLevelKeys: Set[String] = {
      config.entrySet().asScala.map {
        case entry => entry.getKey.takeWhile(_ != '.')
      } toSet
    }
  }

  private val filters = createFilters(metricFiltersConfig, metricFiltersConfig.firstLevelKeys.filterNot(_ == ActorGroups))
  private val groupFilters = {
    if(metricFiltersConfig.hasPath(ActorGroups)) {
      val cfg = metricFiltersConfig.getConfig(ActorGroups)
      createFilters(cfg, cfg.firstLevelKeys)
    } else {
      Map.empty
    }
  }

  private def createFilters(cfg: Config, categories: Set[String]): Map[String, EntityFilter] = {
    import scala.collection.JavaConverters._
    categories map { category =>
      val asRegex = if (cfg.hasPath(s"$category.asRegex")) cfg.getBoolean(s"$category.asRegex") else false
      val includes = cfg.getStringList(s"$category.includes").asScala.map(inc =>
        if (asRegex) RegexPathFilter(inc) else new GlobPathFilter(inc)).toList
      val excludes = cfg.getStringList(s"$category.excludes").asScala.map(exc =>
        if (asRegex) RegexPathFilter(exc) else new GlobPathFilter(exc)).toList

      (category, EntityFilter(includes, excludes))
    } toMap
  }

  def shouldTrack(category: String, entityName: String): Boolean = {
    filters.get(category) match {
      case Some(filter) => filter.accept(entityName)
      case None => false
    }
  }

  def actorShouldBeTrackedUnderGroups(entityName: String): List[String] = {
    val iterable = for((groupName, filter) <- groupFilters if filter.accept(entityName)) yield groupName
    iterable.toList
  }

  def groupNames: Set[String] = groupFilters.keys.toSet
}
