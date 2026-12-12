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

import io.micrometer.core.instrument.{DistributionSummary, ImmutableTag, Tag}

/**
 * Remote messages, measured by the transport rather than by the serializer, so that every remote message is
 * covered whatever serialized it. Per actor system and direction.
 */
object RemoteMetrics {

  val ActorSystem = "actorSystem"
  val Direction = "direction"

  val Inbound = "inbound"
  val Outbound = "outbound"

  private[pekko] val MessageSizeMetricName = "pekko_remote_message_size_bytes"
  private[pekko] val SerializationTimeMetricName = "pekko_remote_serialization_time"

  import PekkoMetricRegistry._

  /** The serialized size of the whole message, including pekko's headers and any instrument metadata. */
  def messageSize(system: String, direction: String): DistributionSummary =
    summary(MessageSizeMetricName, tagSeq(system, direction), "bytes")

  /** The time taken to serialize an outbound message, or to deserialize an inbound one. */
  def serializationTime(system: String, direction: String): TimerWrapper =
    timer(SerializationTimeMetricName, tagSeq(system, direction))

  private def tagSeq(system: String, direction: String): Iterable[Tag] =
    Seq(new ImmutableTag(ActorSystem, system), new ImmutableTag(Direction, direction))
}
