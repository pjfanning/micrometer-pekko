/*
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 */
package com.github.pjfanning.micrometer.pekko

import io.micrometer.core.instrument.{ImmutableTag, Tag}

/** What the per actor and per router metrics share in how they name and tag an entity. */
private[pekko] object EntityTags {

  /** `name` alone when the entity is identified by tags, and with the entity's name appended otherwise. */
  def metricName(name: String, entityName: String): String =
    if (MetricsConfig.identifyByTags) name else s"${name}_$entityName"

  /**
   * An entity's name is the actor system's name followed by the elements of the actor's path, e.g.
   * `my-system/user/orders`. That is what the metric filters match, so it is used as the path unaltered.
   */
  def pathAndSystem(entity: Entity, pathKey: String, systemKey: String): Seq[Tag] = Seq(
    new ImmutableTag(pathKey, entity.name),
    new ImmutableTag(systemKey, entity.name.takeWhile(_ != '/')))
}
