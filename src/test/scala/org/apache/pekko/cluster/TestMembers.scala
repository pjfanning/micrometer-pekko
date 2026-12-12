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
package org.apache.pekko.cluster

import org.apache.pekko.actor.Address
import org.apache.pekko.util.Version

/** Makes cluster members for the tests, whose constructors pekko keeps to itself. */
object TestMembers {
  def joining(address: Address, uid: Long = 1L): Member =
    Member(UniqueAddress(address, uid), Set(ClusterSettings.DcRolePrefix + ClusterSettings.DefaultDataCenter),
      Version.Zero)

  def up(address: Address, uid: Long = 1L): Member = joining(address, uid).copyUp(1)

  def leaving(address: Address, uid: Long = 1L): Member = up(address, uid).copy(MemberStatus.Leaving)

  def removed(address: Address, uid: Long = 1L): Member = Member.removed(UniqueAddress(address, uid))
}
