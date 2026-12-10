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

import scala.collection.JavaConverters._

import io.micrometer.core.instrument.Tag

object MeterLookup {
  /**
   * Read from the gauge itself rather than through the registry, because the gauges of an actor or router
   * are removed from the registry when it stops and the tests look at what they were left at.
   */
  def gaugeValue(gauge: GaugeWrapper): Option[Double] = Some(gauge.value)

  /**
   * Looks a gauge up in the registry by its name and its tags. With
   * `micrometer.pekko.metric.identity-style = "tags"` the per actor and per router metrics share their
   * names, so the name alone does not single one out.
   */

  def gaugeValue(name: String, tags: Iterable[Tag]): Option[Double] =
    Option(PekkoMetricRegistry.getRegistry.find(name).tags(tags.asJava).gauge()).map(_.value())
}
