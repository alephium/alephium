// Copyright 2018 The Alephium Authors
// This file is part of the alephium project.
//
// The library is free software: you can redistribute it and/or modify
// it under the terms of the GNU Lesser General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// The library is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU Lesser General Public License for more details.
//
// You should have received a copy of the GNU Lesser General Public License
// along with the library. If not, see <http://www.gnu.org/licenses/>.

package org.alephium.flow.network.sync

import org.apache.pekko.actor.ActorRef
import org.apache.pekko.testkit.TestProbe

import org.alephium.flow.AlephiumFlowActorSpec
import org.alephium.flow.network.{
  FastBlocksPerWindow,
  FixedWindowRateLimiter,
  LegacyBlocksPerWindow,
  MaxBlocksInFlightPerPeer,
  PacedRateLimiter,
  SyncPeerProfile
}
import org.alephium.flow.network.sync.BrokerStatusTracker.BrokerStatus
import org.alephium.flow.network.sync.SyncState.{BatchSize, BlockBatch, BlockDownloadTask}
import org.alephium.flow.setting.NetworkSetting
import org.alephium.protocol.Generators
import org.alephium.protocol.message.{P2PV2, P2PVersion}
import org.alephium.protocol.model._
import org.alephium.util.{ActorRefT, AVector, Duration}

class BrokerStatusTrackerSpec extends AlephiumFlowActorSpec with Generators {
  val brokerInfo = brokerInfoGen.sample.get

  trait Fixture extends BrokerStatusTracker {
    def networkSetting: NetworkSetting = config.network

    def addNewBroker(version: P2PVersion): ActorRef = {
      val broker = TestProbe().ref
      brokers += ActorRefT(broker) -> BrokerStatus(brokerInfo, version)
      broker
    }
  }

  it should "sample the right size" in new Fixture {
    networkSetting.syncPeerSampleSizeV2 is 5
    addNewBroker(P2PV2)
    samplePeersSize(brokers.size) is 1
    samplePeers().toSeq.toMap.size is 1
    (1 until 4).foreach(_ => addNewBroker(P2PV2))
    samplePeersSize(brokers.size) is 2
    samplePeers().toSeq.toMap.size is 2
    (4 until 9).foreach(_ => addNewBroker(P2PV2))
    samplePeers().toSeq.toMap.size is 3
    samplePeersSize(1024) is 5
    (9 until 25).foreach(_ => addNewBroker(P2PV2))
    samplePeers().toSeq.toMap.size is 5
  }

  behavior of "BrokerStatus"

  trait BrokerStatusFixture {
    val info   = BrokerInfo.unsafe(brokerInfo.cliqueId, 0, brokerConfig.groups, brokerInfo.address)
    val status = BrokerStatus(info, P2PV2)
    val groupRange = AVector.from(brokerConfig.calIntersection(status.info))
    groupRange is AVector(0)

    val chainIndexes = groupRange.flatMap(from =>
      AVector.tabulate(brokerConfig.groups)(to => ChainIndex.unsafe(from, to))
    )

    def genChainTips(height: Int = 0, weight: Weight = Weight.zero) = {
      chainIndexes.map { chainIndex =>
        val block = emptyBlock(blockFlow, chainIndex)
        ChainTip(block.hash, height, weight)
      }
    }
  }

  it should "getChainTip" in new BrokerStatusFixture {
    chainIndexes.foreach(status.getChainTip(_) is None)

    val chainTips = genChainTips()
    status.updateTips(chainTips)
    status.tips.array is (Array.from(chainTips.map(Some(_))) ++ Array.fill(
      brokerConfig.chainNum - chainTips.length
    )(None))

    chainIndexes.foreachWithIndex { case (chainIndex, index) =>
      status.getChainTip(chainIndex) is Some(chainTips(index))
    }
    status.info.contains(GroupIndex.unsafe(1)) is false
    AVector.tabulate(brokerConfig.groups)(to => ChainIndex.unsafe(1, to)).foreach { chainIndex =>
      status.getChainTip(chainIndex) is None
    }
  }

  it should "canDownload" in new BrokerStatusFixture {
    val task = BlockDownloadTask(ChainIndex.unsafe(0, 0), 1, 5, None)
    status.canDownload(task) is false

    status.updateTips(genChainTips(5))
    status.requestNum = MaxBlocksInFlightPerPeer
    status.canDownload(task) is false
    status.requestNum = MaxBlocksInFlightPerPeer - task.size + 1
    status.canDownload(task) is false
    status.requestNum = 0

    status.canDownload(task) is true
    status.addMissedBlocks(task.chainIndex, task.id)
    status.canDownload(task) is false
    status.clearMissedBlocks(task.chainIndex)

    status.canDownload(task) is true
    status.canDownload(task.copy(toHeight = 6)) is false
    status.canDownload(task.copy(chainIndex = ChainIndex.unsafe(1, 1))) is false

    status.pendingTasks.contains(task) is false
    status.pendingTasks.add(task)
    status.canDownload(task) is false

    status.clear()
    status.rateLimiter.clear()
    status.updateTips(genChainTips(Int.MaxValue))
    val task1 = BlockDownloadTask(ChainIndex.unsafe(0, 0), 1, BatchSize, None)
    (0 until LegacyBlocksPerWindow / BatchSize).foreach(_ => status.canDownload(task1) is true)
    status.requestNum is 0
    status.canDownload(task1) is false
  }

  it should "keep at most two full block batches in flight" in new BrokerStatusFixture {
    MaxBlocksInFlightPerPeer is 2 * BatchSize

    status.updateTips(genChainTips(Int.MaxValue))
    val chainIndex = ChainIndex.unsafe(0, 0)
    val tasks = AVector.tabulate(3) { index =>
      BlockDownloadTask(chainIndex, index * BatchSize + 1, (index + 1) * BatchSize, None)
    }
    status.canDownload(tasks(0)) is true
    status.addPendingTask(tasks(0))
    status.canDownload(tasks(1)) is true
    status.addPendingTask(tasks(1))
    status.requestNum is MaxBlocksInFlightPerPeer
    status.canDownload(tasks(2)) is false

    status.removePendingTask(tasks(0))
    status.canDownload(tasks(2)) is true
  }

  it should "select the block window from the peer release" in new BrokerStatusFixture {
    val legacyClientId = "scala-alephium/v4.6.0/Linux/p2p-v2"
    val fastClientId   = s"scala-alephium/${SyncPeerProfile.FastSyncMinVersion}/Linux/p2p-v2"

    val legacy  = BrokerStatus(info, P2PV2, legacyClientId)
    val fast    = BrokerStatus(info, P2PV2, fastClientId)
    val unknown = BrokerStatus(info, P2PV2, "unknown")

    legacy.syncPeerProfile is SyncPeerProfile.Legacy
    legacy.rateLimiter is a[FixedWindowRateLimiter]
    legacy.rateLimiter.tryRequest(LegacyBlocksPerWindow) is true
    legacy.rateLimiter.tryRequest(1) is false

    fast.syncPeerProfile is SyncPeerProfile.Fast
    fast.rateLimiter is a[PacedRateLimiter]
    fast.rateLimiter.tryRequest(FastBlocksPerWindow) is true
    fast.rateLimiter.tryRequest(1) is false
    val retryAfter = fast.rateLimiter.timeUntilAvailable(1).value
    (retryAfter > Duration.zero) is true
    (retryAfter <= fast.syncPeerProfile.windowSize) is true

    unknown.syncPeerProfile is SyncPeerProfile.Legacy
    unknown.rateLimiter is a[FixedWindowRateLimiter]
  }

  it should "keep the block window when clearing sync state" in new BrokerStatusFixture {
    status.rateLimiter.tryRequest(LegacyBlocksPerWindow) is true
    status.clear()
    status.rateLimiter.tryRequest(1) is false
  }

  it should "add/get/remove pending requests" in new BrokerStatusFixture {
    val chainIndex = ChainIndex.unsafe(0, 0)
    val task0      = BlockDownloadTask(chainIndex, 1, 5, None)
    val task1      = task0.copy(fromHeight = 6, toHeight = 10)
    val task2      = task0.copy(fromHeight = 11, toHeight = 15)

    val chains = FlattenIndexedArray.empty[SyncState.SyncStatePerChain]
    val chain =
      SyncState.SyncStatePerChain(chainIndex, chainTipGen.sample.get, ActorRefT(TestProbe().ref))
    chain.batchIds.add(task0.id)
    chains(chainIndex) = chain

    status.pendingTasks.contains(task0) is false
    status.pendingTasks.contains(task1) is false
    status.pendingTasks.contains(task2) is false
    status.recycleTasks(chains) is 0
    status.addPendingTask(task0)
    status.requestNum is 5
    status.addPendingTask(task1)
    status.requestNum is 10

    status.pendingTasks.contains(task0) is true
    status.pendingTasks.contains(task1) is true
    status.pendingTasks.contains(task2) is false
    status.recycleTasks(chains) is 1

    status.removePendingTask(task0)
    status.requestNum is 5
    status.pendingTasks.contains(task0) is false
    status.pendingTasks.contains(task1) is true

    status.removePendingTask(task2)
    status.requestNum is 5
    status.pendingTasks.contains(task0) is false
    status.pendingTasks.contains(task1) is true

    status.removePendingTask(task1)
    status.pendingTasks.contains(task0) is false
    status.pendingTasks.contains(task1) is false
    status.pendingTasks.contains(task2) is false
    status.pendingTasks.isEmpty is true
    status.requestNum is 0
  }

  it should "add/contains/clear missed blocks" in new BrokerStatusFixture {
    val chainIndex = ChainIndex.unsafe(0, 0)
    val batchId    = BlockBatch(1, 5)
    status.containsMissedBlocks(chainIndex, batchId) is false
    status.addMissedBlocks(chainIndex, batchId)
    status.containsMissedBlocks(chainIndex, batchId) is true
    status.clearMissedBlocks(chainIndex)
    status.containsMissedBlocks(chainIndex, batchId) is false
  }

  it should "missOrUnableDownload" in new BrokerStatusFixture {
    val chainIndex = ChainIndex.unsafe(0, 0)
    val batchId0   = BlockBatch(1, 5)
    val batchId1   = BlockBatch(6, 10)
    status.missOrUnableDownload(chainIndex, batchId0) is true
    status.missOrUnableDownload(chainIndex, batchId1) is true

    val block = emptyBlock(blockFlow, chainIndex)
    status.tips(chainIndex) = ChainTip(block.hash, 10, Weight.zero)

    status.addMissedBlocks(chainIndex, batchId0)
    status.missOrUnableDownload(chainIndex, batchId0) is true
    status.missOrUnableDownload(chainIndex, batchId1) is false

    status.addMissedBlocks(chainIndex, batchId1)
    status.missOrUnableDownload(chainIndex, batchId0) is true
    status.missOrUnableDownload(chainIndex, batchId1) is true

    status.tips(chainIndex) = ChainTip(block.hash, 9, Weight.zero)
    status.missOrUnableDownload(chainIndex, batchId0) is true
    status.missOrUnableDownload(chainIndex, batchId1) is true

    status.clearMissedBlocks(chainIndex)
    status.missOrUnableDownload(chainIndex, batchId0) is false
    status.missOrUnableDownload(chainIndex, batchId1) is true
  }

  it should "handleBlockDownload" in new BrokerStatusFixture {
    val chainIndex = ChainIndex.unsafe(0, 0)
    val task0      = BlockDownloadTask(chainIndex, 1, 5, None)
    val task1      = BlockDownloadTask(chainIndex, 6, 10, None)
    status.addPendingTask(task0)
    status.addPendingTask(task1)

    val blockDownloaded0 = AVector((task0, AVector.empty[Block], true))
    status.handleBlockDownloaded(blockDownloaded0)
    status.pendingTasks.contains(task0) is false
    status.pendingTasks.contains(task1) is true
    status.missedBlocks.isEmpty is true

    val blockDownloaded1 = AVector((task1, AVector.empty[Block], false))
    status.handleBlockDownloaded(blockDownloaded1)
    status.pendingTasks.contains(task0) is false
    status.pendingTasks.contains(task1) is false
    status.missedBlocks.keys.toSeq is Seq(chainIndex)
    status.missedBlocks(chainIndex).toSeq is Seq(task1.id)
  }

  it should "clear state" in new BrokerStatusFixture {
    val chainIndex = ChainIndex.unsafe(0, 0)
    status.addPendingTask(BlockDownloadTask(chainIndex, 1, 5, None))
    status.pendingTasks.nonEmpty is true
    status.requestNum is 5
    status.addMissedBlocks(chainIndex, BlockBatch(1, 5))
    status.missedBlocks.nonEmpty is true

    status.clear()
    status.pendingTasks.isEmpty is true
    status.requestNum is 0
    status.missedBlocks.isEmpty is true
  }
}
