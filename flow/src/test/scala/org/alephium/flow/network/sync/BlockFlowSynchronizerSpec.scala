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

import scala.collection.mutable
import scala.reflect.ClassTag

import org.apache.pekko.actor.{Cancellable, PoisonPill, Props}
import org.apache.pekko.testkit.{EventFilter, TestActorRef, TestProbe}
import org.scalacheck.Gen

import org.alephium.flow.FlowFixture
import org.alephium.flow.core.maxSyncBlocksPerChain
import org.alephium.flow.handler.{ChainHandler, DependencyHandler, FlowHandler, TestUtils}
import org.alephium.flow.model.DataOrigin
import org.alephium.flow.network.{
  FastBlocksPerWindow,
  InterCliqueManager,
  LegacyBlocksPerWindow,
  MaxBlocksInFlightPerPeer,
  PacedRateLimiter,
  RateLimiter,
  SlidingWindowRateLimiter,
  SyncPeerProfile
}
import org.alephium.flow.network.broker.{
  BrokerHandler,
  ChainTipInfo,
  InboundConnection,
  MisbehaviorManager
}
import org.alephium.protocol.ALPH
import org.alephium.protocol.Generators
import org.alephium.protocol.message.{P2PV2, P2PVersion}
import org.alephium.protocol.model._
import org.alephium.util.{ActorRefT, AlephiumActorSpec, AVector, Duration, TimeStamp}

// scalastyle:off file.size.limit
class BlockFlowSynchronizerSpec extends AlephiumActorSpec {
  import BrokerStatusTracker._

  override def actorSystemConfig = AlephiumActorSpec.debugConfig

  trait Fixture extends FlowFixture with Generators {
    override val configValues: Map[String, Any] = Map(
      ("alephium.network.enable-p2p-v2", true)
    )

    lazy val (allHandlers, allProbes) = TestUtils.createAllHandlersProbe
    lazy val blockFlowSynchronizer = TestActorRef[BlockFlowSynchronizer](
      Props(new BlockFlowSynchronizer(blockFlow, allHandlers))
    )
    lazy val blockFlowSynchronizerActor = blockFlowSynchronizer.underlyingActor

    def blockProcessed(block: Block): Unit = {
      blockFlowSynchronizer ! ChainHandler.FlowDataAdded(block, DataOrigin.Local, TimeStamp.now())
    }

    def addBroker(version: P2PVersion = P2PV2): (BrokerActor, BrokerStatus, TestProbe) = {
      val brokerInfo =
        BrokerInfo.unsafe(CliqueId.generate, 0, 1, socketAddressGen.sample.get)
      addBroker(brokerInfo, version)
    }

    def addBroker(
        brokerInfo: BrokerInfo,
        version: P2PVersion
    ): (BrokerActor, BrokerStatus, TestProbe) = {
      addBroker(brokerInfo, version, "")
    }

    def addBroker(
        brokerInfo: BrokerInfo,
        version: P2PVersion,
        clientInfo: String
    ): (BrokerActor, BrokerStatus, TestProbe) = {
      val probe                    = TestProbe()
      val brokerActor: BrokerActor = ActorRefT(probe.ref)
      probe.send(
        blockFlowSynchronizer,
        InterCliqueManager.HandShaked(
          probe.ref,
          brokerInfo,
          InboundConnection,
          clientInfo,
          version
        )
      )
      val brokerStatus = blockFlowSynchronizerActor.getBrokerStatus(brokerActor).get
      (brokerActor, brokerStatus, probe)
    }

    def addBrokerWithRateLimiter(
        rateLimiter: RateLimiter
    ): (BrokerActor, BrokerStatus, TestProbe) = {
      val probe                    = TestProbe()
      val brokerActor: BrokerActor = ActorRefT(probe.ref)
      val brokerInfo =
        BrokerInfo.unsafe(CliqueId.generate, 0, 1, socketAddressGen.sample.get)
      val brokerStatus = new BrokerStatus(
        brokerInfo,
        P2PV2,
        SyncPeerProfile.Fast,
        FlattenIndexedArray.empty,
        rateLimiter
      )
      blockFlowSynchronizerActor.brokers.addOne(brokerActor -> brokerStatus)
      (brokerActor, brokerStatus, probe)
    }
  }

  it should "add/remove brokers" in new Fixture {
    blockFlowSynchronizerActor.brokers.isEmpty is true

    val probe  = TestProbe()
    val broker = brokerInfoGen.sample.get
    probe.send(
      blockFlowSynchronizer,
      InterCliqueManager.HandShaked(probe.ref, broker, InboundConnection, "", P2PV2)
    )
    eventually(blockFlowSynchronizerActor.brokers.toMap.contains(probe.ref) is true)

    system.stop(probe.ref)
    eventually(blockFlowSynchronizerActor.brokers.isEmpty is true)
  }

  it should "use the fast sync profile for this release" in new Fixture {
    val brokerInfo     = brokerInfoGen.sample.get
    val clientInfo     = s"scala-alephium/${SyncPeerProfile.FastSyncMinVersion}/Linux/p2p-v2"
    val (_, status, _) = addBroker(brokerInfo, P2PV2, clientInfo)

    status.syncPeerProfile is SyncPeerProfile.Fast
  }

  it should "handle block announcement" in new Fixture {
    val broker     = TestProbe()
    val brokerInfo = brokerInfoGen.sample.get
    val blockHash  = BlockHash.generate

    broker.send(
      blockFlowSynchronizer,
      InterCliqueManager.HandShaked(broker.ref, brokerInfo, InboundConnection, "", P2PV2)
    )
    eventually(blockFlowSynchronizerActor.brokers.toMap.contains(broker.ref) is true)
    broker.send(blockFlowSynchronizer, BlockFlowSynchronizer.BlockAnnouncement(blockHash))
    broker.expectMsg(BrokerHandler.DownloadBlocks(AVector(blockHash)))
    eventually(blockFlowSynchronizerActor.fetching.states.contains(blockHash) is true)
  }

  behavior of "BlockFlowSynchronizerV2"

  implicit class RichFlattenIndexedArray[T: ClassTag](array: FlattenIndexedArray[T]) {
    def toAVector: AVector[T] = {
      AVector.from(array.array.collect { case Some(value) => value })
    }

    def size: Int = array.array.count(_.isDefined)
  }

  trait BlockFlowSynchronizerV2Fixture extends Fixture {
    import SyncState._

    override val configValues: Map[String, Any] = Map(
      ("alephium.broker.broker-num", 1),
      ("alephium.network.enable-p2p-v2", true)
    )

    @scala.annotation.tailrec
    final def genBlockHash(chainIndex: ChainIndex): BlockHash = {
      val blockHash = BlockHash.generate
      if (ChainIndex.from(blockHash) == chainIndex) blockHash else genBlockHash(chainIndex)
    }

    def genChainTips: AVector[ChainTip] = {
      brokerConfig.chainIndexes.map { chainIndex =>
        val blockHash = genBlockHash(chainIndex)
        chainTipGen.sample.get.copy(hash = blockHash)
      }
    }

    def addSyncingChain(chainIndex: ChainIndex, tipHeight: Int, originPeer: BrokerActor) = {
      val bestTip = chainTipGen.sample.get.copy(hash = genBlockHash(chainIndex), height = tipHeight)
      blockFlowSynchronizerActor.getBrokerStatus(originPeer).foreach(_.updateTips(AVector(bestTip)))
      val syncState = SyncStatePerChain(chainIndex, bestTip, originPeer)
      blockFlowSynchronizerActor.syncingChains(chainIndex) = Some(syncState)
      syncState
    }

    def addSyncingChain(chain: SyncStatePerChain) = {
      blockFlowSynchronizerActor
        .getBrokerStatus(chain.originBroker)
        .foreach(_.updateTips(AVector(chain.bestTip)))
      blockFlowSynchronizerActor.syncingChains(chain.chainIndex) = Some(chain)
    }

    def genTasks(chainIndex: ChainIndex, size: Int) = {
      val toHeader = emptyBlock(blockFlow, chainIndex).header
      AVector.from(0 until size).map { index =>
        val fromHeight = BatchSize * index + 1
        val toHeight   = BatchSize * (index + 1)
        BlockDownloadTask(chainIndex, fromHeight, toHeight, Some(toHeader))
      }
    }
  }

  it should "sync using v2 before danube" in new BlockFlowSynchronizerV2Fixture {
    setHardForkBefore(HardFork.Danube)
    addBroker()
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizer ! BlockFlowSynchronizer.Sync
    allProbes.flowHandler.expectMsg(FlowHandler.GetChainState)
    allProbes.flowHandler.expectNoMessage()
  }

  it should "sync using v2 since danube" in new BlockFlowSynchronizerV2Fixture {
    setHardForkSince(HardFork.Danube)
    addBroker()
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizer ! BlockFlowSynchronizer.Sync
    allProbes.flowHandler.expectMsg(FlowHandler.GetChainState)
    allProbes.flowHandler.expectNoMessage()
  }

  it should "forward flow data to dependency handler" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    probe.ignoreMsg { case _: BrokerHandler.SendChainState => true }
    blockFlowSynchronizerActor.isNodeSynced is false
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    val block = emptyBlock(blockFlow, ChainIndex.unsafe(0, 0))
    blockFlowSynchronizer ! BlockFlowSynchronizer.AddFlowData(AVector(block), DataOrigin.Local)
    eventually(
      allProbes.dependencyHandler.expectMsg(
        DependencyHandler.AddFlowData(AVector(block), DataOrigin.Local)
      )
    )

    blockFlowSynchronizerActor.isSyncingUsingV2 = true
    blockFlowSynchronizer ! BlockFlowSynchronizer.AddFlowData(AVector(block), DataOrigin.Local)
    allProbes.dependencyHandler.expectNoMessage()

    val chainTips = genChainTips
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(chainTips)
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(chainTips, false),
      brokerActor.ref
    )
    eventually(blockFlowSynchronizerActor.isNearSynced is true)
    blockFlowSynchronizer ! BlockFlowSynchronizer.AddFlowData(AVector(block), DataOrigin.Local)
    eventually(
      allProbes.dependencyHandler.expectMsg(
        DependencyHandler.AddFlowData(AVector(block), DataOrigin.Local)
      )
    )
  }

  it should "handle self chain state" in new BlockFlowSynchronizerV2Fixture {
    val (_, _, probe) = addBroker()
    val chainTips     = genChainTips
    blockFlowSynchronizerActor.selfChainTips.size is 0
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(chainTips)
    blockFlowSynchronizerActor.selfChainTips.toAVector is chainTips
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    probe.expectMsg(BrokerHandler.SendChainState(chainTips))
  }

  it should "handle peer chain state" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor0, brokerStatus0, _) = addBroker()
    val chainTips0                       = genChainTips
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(chainTips0, true),
      brokerActor0.ref
    )
    brokerConfig.chainIndexes.foreach { chainIndex =>
      val index = chainIndex.from.value * brokerConfig.groups + chainIndex.to.value
      blockFlowSynchronizerActor.bestChainTips(chainIndex) is Some(
        (brokerActor0, chainTips0(index))
      )
    }
    brokerStatus0.tips.toAVector is chainTips0
    eventually(blockFlowSynchronizerActor.nearlySyncedRemoteBrokers.contains(brokerActor0) is true)

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(chainTips0, false),
      brokerActor0.ref
    )
    eventually(blockFlowSynchronizerActor.nearlySyncedRemoteBrokers.contains(brokerActor0) is false)

    val (brokerActor1, brokerStatus1, _) = addBroker()
    val chainTips1                       = genChainTips
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(chainTips1, false),
      brokerActor1.ref
    )
    brokerConfig.chainIndexes.foreach { chainIndex =>
      val index     = chainIndex.flattenIndex
      val chainTip0 = chainTips0(index)
      val chainTip1 = chainTips1(index)
      if (SyncState.compareChainTips(chainTip1, chainTip0) > 0) {
        blockFlowSynchronizerActor.bestChainTips(chainIndex) is Some((brokerActor1, chainTip1))
      } else {
        blockFlowSynchronizerActor.bestChainTips(chainIndex) is Some((brokerActor0, chainTip0))
      }
    }
    brokerStatus1.tips.toAVector is chainTips1
    eventually(blockFlowSynchronizerActor.nearlySyncedRemoteBrokers.contains(brokerActor1) is false)
  }

  it should "send chain state to nearly synced remote brokers" in new BlockFlowSynchronizerV2Fixture {
    override val configValues: Map[String, Any] = Map(
      ("alephium.broker.broker-num", 1),
      ("alephium.network.enable-p2p-v2", true),
      ("alephium.network.sync-peer-sample-size-v2", 0)
    )

    val brokers = (0 until 4).map(_ => addBroker())
    blockFlowSynchronizerActor.brokers.size is brokers.length
    blockFlowSynchronizerActor.samplePeers().isEmpty is true

    val broker = brokers(nextInt(0, brokers.length - 1))
    blockFlowSynchronizerActor.nearlySyncedRemoteBrokers.isEmpty is true

    val chainTips = genChainTips
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(chainTips, true),
      broker._1.ref
    )
    eventually(blockFlowSynchronizerActor.nearlySyncedRemoteBrokers.contains(broker._1) is true)
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(chainTips)
    broker._3.expectMsg(BrokerHandler.SendChainState(chainTips))
    eventually(blockFlowSynchronizerActor.nearlySyncedRemoteBrokers.isEmpty is true)
  }

  it should "handle self chain state and start syncing" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    val selfChainTips           = genChainTips
    val bestChainTips = selfChainTips.map(tip => tip.copy(weight = tip.weight + Weight(1)))

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(bestChainTips, false),
      brokerActor.ref
    )
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)
    probe.expectMsg(BrokerHandler.SendChainState(selfChainTips))

    blockFlowSynchronizerActor.syncingChains.size is brokerConfig.chainIndexes.length
    brokerConfig.chainIndexes.foreach { chainIndex =>
      val index     = chainIndex.from.value * brokerConfig.groups + chainIndex.to.value
      val syncState = blockFlowSynchronizerActor.syncingChains(chainIndex).value
      syncState.chainIndex is chainIndex
      syncState.originBroker is brokerActor
      syncState.bestTip is bestChainTips(index)
    }

    val request = brokerConfig.chainIndexes.map { chainIndex =>
      val index   = chainIndex.from.value * brokerConfig.groups + chainIndex.to.value
      val selfTip = selfChainTips(index)
      val bestTip = bestChainTips(index)
      ChainTipInfo(chainIndex, bestTip, selfTip)
    }
    probe.expectMsg(BrokerHandler.GetAncestors(request))
  }

  it should "only sync those chains that need to be synchronized" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    val selfChainTips           = genChainTips
    val selfChainTip            = selfChainTips(0)
    val bestChainTip            = selfChainTip.copy(weight = selfChainTip.weight + Weight(1))
    val bestChainTips           = selfChainTips.replace(0, bestChainTip)

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(bestChainTips, false),
      brokerActor.ref
    )
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)
    probe.expectMsg(BrokerHandler.SendChainState(selfChainTips))

    val chainIndex = ChainIndex.unsafe(0, 0)
    blockFlowSynchronizerActor.syncingChains.size is 1
    val syncState = blockFlowSynchronizerActor.syncingChains(chainIndex).value
    syncState.chainIndex is chainIndex
    syncState.originBroker is brokerActor
    syncState.bestTip is bestChainTip
    probe.expectMsg(
      BrokerHandler.GetAncestors(AVector(ChainTipInfo(chainIndex, bestChainTip, selfChainTip)))
    )
  }

  it should "not start syncing if self chain tip better than peers" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    val bestChainTips           = genChainTips
    val selfChainTips = bestChainTips.map(tip => tip.copy(weight = tip.weight + Weight(1)))

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(bestChainTips, false),
      brokerActor.ref
    )
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)
    probe.expectMsg(BrokerHandler.SendChainState(selfChainTips))
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    probe.expectNoMessage()
  }

  it should "start syncing from multiple peers" in new BlockFlowSynchronizerV2Fixture {
    val cliqueId                  = CliqueId.generate
    val brokerInfo0               = BrokerInfo.unsafe(cliqueId, 0, 2, socketAddressGen.sample.get)
    val brokerInfo1               = BrokerInfo.unsafe(cliqueId, 1, 2, socketAddressGen.sample.get)
    val (brokerActor0, _, probe0) = addBroker(brokerInfo0, P2PV2)
    val (brokerActor1, _, probe1) = addBroker(brokerInfo1, P2PV2)

    val selfChainTips = genChainTips
    val selfChainTip0 = selfChainTips(0)
    val selfChainTip1 = selfChainTips(brokerConfig.groups)
    val bestChainTip0 = selfChainTip0.copy(weight = selfChainTip0.weight + Weight(1))
    val bestChainTip1 = selfChainTip1.copy(weight = selfChainTip1.weight + Weight(1))

    probe0.ignoreMsg { case _: BrokerHandler.SendChainState => true }
    probe1.ignoreMsg { case _: BrokerHandler.SendChainState => true }
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(AVector(bestChainTip0), false),
      brokerActor0.ref
    )
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(AVector(bestChainTip1), false),
      brokerActor1.ref
    )
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)
    blockFlowSynchronizerActor.isSyncingUsingV2 is true

    val chainIndex0 = ChainIndex.unsafe(0, 0)
    val chainIndex1 = ChainIndex.unsafe(1, 0)
    blockFlowSynchronizerActor.syncingChains.size is 2
    val syncState0 = blockFlowSynchronizerActor.syncingChains(chainIndex0).value
    syncState0.chainIndex is chainIndex0
    syncState0.originBroker is brokerActor0
    syncState0.bestTip is bestChainTip0
    val syncState1 = blockFlowSynchronizerActor.syncingChains(chainIndex1).value
    syncState1.chainIndex is chainIndex1
    syncState1.originBroker is brokerActor1
    syncState1.bestTip is bestChainTip1
    probe0.expectMsg(
      BrokerHandler.GetAncestors(AVector(ChainTipInfo(chainIndex0, bestChainTip0, selfChainTip0)))
    )
    probe1.expectMsg(
      BrokerHandler.GetAncestors(AVector(ChainTipInfo(chainIndex1, bestChainTip1, selfChainTip1)))
    )
  }

  it should "select one coherent remote clique per sync round" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor0, _, probe0) = addBroker()
    val (brokerActor1, _, probe1) = addBroker()
    val selfChainTips             = genChainTips
    val selfChainTip0             = selfChainTips(0)
    val selfChainTip1             = selfChainTips(1)
    val bestChainTip0             = selfChainTip0.copy(weight = selfChainTip0.weight + Weight(2))
    val bestChainTip1             = selfChainTip1.copy(weight = selfChainTip1.weight + Weight(1))

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(AVector(bestChainTip0), false),
      brokerActor0.ref
    )
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(AVector(bestChainTip1), false),
      brokerActor1.ref
    )
    probe0.ignoreMsg { case _: BrokerHandler.SendChainState => true }
    probe1.ignoreMsg { case _: BrokerHandler.SendChainState => true }

    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)

    blockFlowSynchronizerActor.syncingChains.size is 1
    blockFlowSynchronizerActor.syncingChains(selfChainTip0.chainIndex).value.originBroker is
      brokerActor0
    blockFlowSynchronizerActor.syncingChains(selfChainTip1.chainIndex) is None
    probe0.expectMsg(
      BrokerHandler.GetAncestors(
        AVector(ChainTipInfo(selfChainTip0.chainIndex, bestChainTip0, selfChainTip0))
      )
    )
    probe1.expectNoMessage()
  }

  it should "download latest blocks from the origin broker" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val (brokerActor0, brokerStatus0, probe0) = addBroker()
    val (_, brokerStatus1, probe1)            = addBroker()
    val chainIndex                            = ChainIndex.unsafe(0, 0)

    blockFlowSynchronizerActor.isSyncingUsingV2 = true
    val syncingChain = addSyncingChain(chainIndex, 200, brokerActor0)
    syncingChain.nextFromHeight = 191
    brokerStatus1.updateTips(AVector(syncingChain.bestTip))

    val selfChainTip = syncingChain.bestTip.copy(weight =
      Weight(syncingChain.bestTip.weight.value.subtract(BigInt(1)))
    )
    val selfChainTips = genChainTips.replace(0, selfChainTip)
    probe0.ignoreMsg { case _: BrokerHandler.SendChainState => true }
    probe1.ignoreMsg { case _: BrokerHandler.SendChainState => true }
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)

    val task = BlockDownloadTask(
      chainIndex,
      191,
      200,
      None,
      Some(syncingChain.bestTip.hash)
    )
    brokerStatus0.canDownload(task) is true
    brokerStatus1.canDownload(task) is true

    blockProcessed(emptyBlock(blockFlow, chainIndex))
    probe0.expectMsg(BrokerHandler.DownloadBlockTasks(AVector(task)))
    probe1.expectNoMessage()

    brokerStatus0.requestNum = MaxBlocksInFlightPerPeer
    brokerStatus0.canDownload(task) is false
    brokerStatus1.canDownload(task) is true
    syncingChain.nextFromHeight = 191
    blockProcessed(emptyBlock(blockFlow, chainIndex))
    probe0.expectNoMessage()
    probe1.expectNoMessage()
  }

  it should "test needToStartNextSyncRound" in new BlockFlowSynchronizerV2Fixture {
    val (broker, status, _) = addBroker()
    brokerConfig.chainIndexes.foreach { chainIndex =>
      blockFlowSynchronizerActor.needToStartNextSyncRound() is false
      val chainState = addSyncingChain(chainIndex, 1, broker)
      blockFlowSynchronizerActor.selfChainTips(chainIndex) = chainState.bestTip
    }

    brokerConfig.chainIndexes.foreach { _ =>
      blockFlowSynchronizerActor.needToStartNextSyncRound() is false
    }
    blockFlowSynchronizerActor.needToStartNextSyncRound() is false

    val index      = nextInt(brokerConfig.chainIndexes.length - 1)
    val chainIndex = brokerConfig.chainIndexes(index)
    val chainState = blockFlowSynchronizerActor.syncingChains(chainIndex).value
    status.updateTips(
      AVector(chainState.bestTip.copy(weight = chainState.bestTip.weight + Weight(1)))
    )
    blockFlowSynchronizerActor.recomputeBestChainTips()
    blockFlowSynchronizerActor.needToStartNextSyncRound() is true
  }

  it should "clear the sync state once the node is synced" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, brokerStatus, probe) = addBroker()
    probe.ignoreMsg { case _: BrokerHandler.SendChainState => true }

    val selfChainTips   = genChainTips
    val remoteChainTips = selfChainTips.map(tip => tip.copy(weight = tip.weight + Weight(1)))
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(remoteChainTips, false),
      brokerActor.ref
    )
    eventually(brokerStatus.tips.toAVector is remoteChainTips)

    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)
    eventually {
      probe.expectMsgPF() { case _: BrokerHandler.GetAncestors => true }
      blockFlowSynchronizerActor.selfChainTips.toAVector is selfChainTips
      blockFlowSynchronizerActor.isSyncingUsingV2 is true
      blockFlowSynchronizerActor.syncingChains.isEmpty is false
    }

    EventFilter.debug(start = "Clear syncing state and resync", occurrences = 0).intercept {
      blockFlowSynchronizer ! FlowHandler.UpdateChainState(remoteChainTips)
    }
    eventually {
      blockFlowSynchronizerActor.selfChainTips.toAVector is remoteChainTips
      blockFlowSynchronizerActor.isSyncingUsingV2 is false
      blockFlowSynchronizerActor.syncingChains.isEmpty is true
    }
  }

  it should "defer an unchanged Sync V2 target after active dependencies are evicted" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    val selfTips                = genChainTips
    val selfTip                 = selfTips.head
    val bestTip                 = selfTip.copy(weight = selfTip.weight + Weight(1))
    val bestTips                = selfTips.replace(0, bestTip)
    val chainIndex              = selfTip.chainIndex

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(bestTips, false),
      brokerActor.ref
    )
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfTips)
    probe.expectMsg(BrokerHandler.SendChainState(selfTips))
    val request = BrokerHandler.GetAncestors(
      AVector(ChainTipInfo(chainIndex, bestTip, selfTip))
    )
    probe.expectMsg(request)

    val oldState = blockFlowSynchronizerActor.syncingChains(chainIndex).value
    val targetId = blockFlowSynchronizerActor.activeSyncTarget.value.id
    val block    = emptyBlock(blockFlow, chainIndex)
    oldState.validating.addOne(block.hash)
    blockFlowSynchronizer ! DependencyHandler.PendingFlowDataEvicted(
      AVector(block.hash),
      DependencyHandler.Expired
    )

    blockFlowSynchronizerActor.dependencyEvictionRecoveryTask.isDefined is true
    val recoveryTask = blockFlowSynchronizerActor.dependencyEvictionRecoveryTask.value
    blockFlowSynchronizer ! DependencyHandler.PendingFlowDataEvicted(
      AVector(block.hash),
      DependencyHandler.CapacityReached
    )
    blockFlowSynchronizerActor.dependencyEvictionRecoveryTask.value is recoveryTask
    blockFlowSynchronizerActor.evictedPendingHashes.toSet is Set(block.hash)

    val staleDownloadTask = new Cancellable {
      private var cancelled = false
      override def cancel(): Boolean = {
        cancelled = true
        true
      }
      override def isCancelled: Boolean = cancelled
    }
    blockFlowSynchronizerActor.continueDownloadTask = Some(staleDownloadTask)

    blockFlowSynchronizer ! BlockFlowSynchronizer.RecoverFromDependencyEviction

    blockFlowSynchronizerActor.syncingChains(chainIndex) is None
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizerActor.deferredSyncTargets.contains(targetId) is true
    blockFlowSynchronizerActor.dependencyEvictionRecoveryTask is None
    blockFlowSynchronizerActor.evictedPendingHashes.isEmpty is true
    blockFlowSynchronizerActor.continueDownloadTask is None
    staleDownloadTask.isCancelled is true
    probe.expectNoMessage()
  }

  it should "ignore dependency evictions unrelated to active validation" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    val chainIndex              = ChainIndex.unsafe(0, 0)
    val syncingChain            = addSyncingChain(chainIndex, 10, brokerActor)
    val validating              = emptyBlock(blockFlow, chainIndex).hash
    val unrelated               = emptyBlock(blockFlow, chainIndex).hash
    syncingChain.validating.addOne(validating)
    blockFlowSynchronizerActor.isSyncingUsingV2 = true

    blockFlowSynchronizer ! DependencyHandler.PendingFlowDataEvicted(
      AVector(unrelated),
      DependencyHandler.Expired
    )

    blockFlowSynchronizerActor.dependencyEvictionRecoveryTask is None
    blockFlowSynchronizerActor.evictedPendingHashes.isEmpty is true
    blockFlowSynchronizerActor.syncingChains(chainIndex).value is syncingChain
    probe.expectNoMessage()
  }

  it should "audit stalled validation and recover missing dependencies" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    val selfTips                = genChainTips
    val selfTip                 = selfTips.head
    val bestTip                 = selfTip.copy(weight = selfTip.weight + Weight(1))
    val bestTips                = selfTips.replace(0, bestTip)
    val chainIndex              = selfTip.chainIndex

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(bestTips, false),
      brokerActor.ref
    )
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfTips)
    probe.expectMsg(BrokerHandler.SendChainState(selfTips))
    val request = BrokerHandler.GetAncestors(
      AVector(ChainTipInfo(chainIndex, bestTip, selfTip))
    )
    probe.expectMsg(request)

    val syncingChain = blockFlowSynchronizerActor.syncingChains(chainIndex).value
    val block        = emptyBlock(blockFlow, chainIndex)
    val now          = TimeStamp.now()
    syncingChain.validating.addOne(block.hash)
    syncingChain.lastValidationProgressAt = now.minusUnsafe(config.network.dependencyExpiryPeriod)

    blockFlowSynchronizerActor.auditStalledValidation(now)
    allProbes.dependencyHandler.expectMsg(DependencyHandler.GetPendings)
    blockFlowSynchronizerActor.dependencyAuditInFlight is true
    blockFlowSynchronizerActor.auditedValidatingHashes.toSet is Set(block.hash)

    blockFlowSynchronizer ! DependencyHandler.Pendings(AVector.empty)

    blockFlowSynchronizerActor.dependencyAuditInFlight is false
    blockFlowSynchronizerActor.auditedValidatingHashes.isEmpty is true
    blockFlowSynchronizerActor.dependencyEvictionRecoveryTask.isDefined is true
    blockFlowSynchronizer ! BlockFlowSynchronizer.RecoverFromDependencyEviction
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizerActor.syncingChains(chainIndex) is None
    probe.expectNoMessage()
  }

  it should "leave stalled validation alone while dependencies are still pending" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    val chainIndex              = ChainIndex.unsafe(0, 0)
    val syncingChain            = addSyncingChain(chainIndex, 10, brokerActor)
    val block                   = emptyBlock(blockFlow, chainIndex)
    val now                     = TimeStamp.now()
    syncingChain.validating.addOne(block.hash)
    syncingChain.lastValidationProgressAt = now.minusUnsafe(config.network.dependencyExpiryPeriod)
    blockFlowSynchronizerActor.isSyncingUsingV2 = true

    blockFlowSynchronizerActor.auditStalledValidation(now)
    allProbes.dependencyHandler.expectMsg(DependencyHandler.GetPendings)
    blockFlowSynchronizer ! DependencyHandler.Pendings(AVector(block.hash))

    blockFlowSynchronizerActor.dependencyAuditInFlight is false
    blockFlowSynchronizerActor.dependencyEvictionRecoveryTask is None
    syncingChain.validating.toSet is Set(block.hash)
    blockFlowSynchronizerActor.auditStalledValidation(now)
    allProbes.dependencyHandler.expectNoMessage()
    probe.expectNoMessage()
  }

  it should "reconcile stalled validation with blocks already in storage" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    val chainIndex              = ChainIndex.unsafe(0, 0)
    val syncingChain            = addSyncingChain(chainIndex, 10, brokerActor)
    val block                   = emptyBlock(blockFlow, chainIndex)
    addAndCheck(blockFlow, block)
    val now = TimeStamp.now()
    syncingChain.validating.addOne(block.hash)
    syncingChain.lastValidationProgressAt = now.minusUnsafe(config.network.dependencyExpiryPeriod)
    blockFlowSynchronizerActor.isSyncingUsingV2 = true

    blockFlowSynchronizerActor.auditStalledValidation(now)
    allProbes.dependencyHandler.expectMsg(DependencyHandler.GetPendings)
    blockFlowSynchronizer ! DependencyHandler.Pendings(AVector.empty)

    syncingChain.validating.isEmpty is true
    blockFlowSynchronizerActor.dependencyEvictionRecoveryTask is None
    probe.expectNoMessage()
  }

  it should "request stalled block and header dependencies by hash" in new BlockFlowSynchronizerV2Fixture {
    override val configValues: Map[String, Any] = Map(
      ("alephium.broker.broker-num", 4),
      ("alephium.broker.groups", 4),
      ("alephium.network.enable-p2p-v2", true)
    )

    val (brokerActor, _, probe) = addBroker()
    val selfTips                = genChainTips
    val selfTip                 = selfTips.head
    val bestTip                 = selfTip.copy(weight = selfTip.weight + Weight(1))
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(AVector(bestTip), false),
      brokerActor.ref
    )
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfTips)
    probe.expectMsg(BrokerHandler.SendChainState(selfTips))
    probe.expectMsg(
      BrokerHandler.GetAncestors(AVector(ChainTipInfo(selfTip.chainIndex, bestTip, selfTip)))
    )

    val syncingChain  = blockFlowSynchronizerActor.syncingChains(selfTip.chainIndex).value
    val root          = genBlockHash(selfTip.chainIndex)
    val missingBlock  = genBlockHash(ChainIndex.unsafe(0, 1))
    val missingHeader = genBlockHash(ChainIndex.unsafe(1, 2))
    val now           = TimeStamp.now()
    syncingChain.validating.addOne(root)
    syncingChain.lastValidationProgressAt =
      now.minusUnsafe(blockFlowSynchronizerActor.missingDependencyRetryPeriod)

    blockFlowSynchronizerActor.auditMissingDependencies(now)
    allProbes.dependencyHandler.expectMsg(
      DependencyHandler.GetMissingDependencies(
        AVector(root),
        SyncState.MaxMissingDependenciesPerQuery
      )
    )
    blockFlowSynchronizer ! DependencyHandler.MissingDependencies(
      AVector(root),
      AVector(root),
      AVector(missingBlock, missingHeader)
    )

    probe.expectMsgAllOf(
      BrokerHandler.DownloadBlocks(AVector(missingBlock)),
      BrokerHandler.DownloadHeaders(AVector(missingHeader))
    )
    blockFlowSynchronizerActor.requestedDependencyHashes.toSet is
      Set(missingBlock, missingHeader)
  }

  it should "request assignable dependencies around an unavailable hash" in new BlockFlowSynchronizerV2Fixture {
    val (originBroker, _, originProbe)     = addBroker()
    val (fallbackBroker, _, fallbackProbe) = addBroker()
    val chainIndex                         = ChainIndex.unsafe(0, 0)
    val syncingChain                       = addSyncingChain(chainIndex, 10, originBroker)
    val root                               = genBlockHash(chainIndex)
    val selectedBefore                     = genBlockHash(chainIndex)
    val unavailable                        = genBlockHash(chainIndex)
    val selectedAfter                      = genBlockHash(chainIndex)

    syncingChain.validating.addOne(root)
    blockFlowSynchronizerActor.isSyncingUsingV2 = true
    blockFlowSynchronizerActor.missingDependencyQueryInFlight = true
    blockFlowSynchronizerActor.dependencyFetchPeers.put(
      unavailable,
      mutable.HashSet(originBroker, fallbackBroker)
    )

    blockFlowSynchronizer ! DependencyHandler.MissingDependencies(
      AVector(root),
      AVector(root),
      AVector(selectedBefore, unavailable, selectedAfter)
    )

    originProbe.expectMsg(BrokerHandler.DownloadBlocks(AVector(selectedBefore)))
    fallbackProbe.expectMsg(BrokerHandler.DownloadBlocks(AVector(selectedAfter)))
    blockFlowSynchronizerActor.requestedDependencyHashes.toSet is
      Set(selectedBefore, selectedAfter)
    blockFlowSynchronizerActor.isSyncingUsingV2 is true
    blockFlowSynchronizerActor.syncingChains(chainIndex).value is syncingChain
  }

  it should "forward explicitly requested dependencies during a far sync" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, brokerStatus, probe) = addBroker()
    val selfTips                           = genChainTips
    val selfTip                            = selfTips.head
    val bestTip                            = selfTip.copy(weight = selfTip.weight + Weight(1))
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(AVector(bestTip), false),
      brokerActor.ref
    )
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfTips)
    probe.expectMsg(BrokerHandler.SendChainState(selfTips))
    probe.expectMsg(
      BrokerHandler.GetAncestors(AVector(ChainTipInfo(selfTip.chainIndex, bestTip, selfTip)))
    )

    val dependency = emptyBlock(blockFlow, selfTip.chainIndex)
    blockFlowSynchronizerActor.requestedDependencyHashes.addOne(dependency.hash)
    probe.send(
      blockFlowSynchronizer,
      BlockFlowSynchronizer.AddFlowData(
        AVector(dependency),
        DataOrigin.InterClique(brokerStatus.info)
      )
    )

    allProbes.dependencyHandler.expectMsg(
      DependencyHandler.AddFlowData(
        AVector(dependency),
        DataOrigin.InterClique(brokerStatus.info)
      )
    )
    blockFlowSynchronizerActor.requestedDependencyHashes.isEmpty is true
  }

  it should "keep accepting requested dependencies while re-auditing a stalled validation" in new BlockFlowSynchronizerV2Fixture {
    val (broker, brokerStatus, probe) = addBroker()
    val chainIndex                    = ChainIndex.unsafe(0, 0)
    val syncingChain                  = addSyncingChain(chainIndex, 10, broker)
    val root                          = genBlockHash(chainIndex)
    val dependency                    = emptyBlock(blockFlow, chainIndex)
    val now                           = TimeStamp.now()

    syncingChain.validating.addOne(root)
    syncingChain.lastValidationProgressAt =
      now.minusUnsafe(blockFlowSynchronizerActor.missingDependencyRetryPeriod)
    blockFlowSynchronizerActor.isSyncingUsingV2 = true
    blockFlowSynchronizerActor.requestedDependencyHashes.addOne(dependency.hash)

    blockFlowSynchronizerActor.auditMissingDependencies(now)
    allProbes.dependencyHandler.expectMsgType[DependencyHandler.GetMissingDependencies]
    blockFlowSynchronizerActor.requestedDependencyHashes.contains(dependency.hash) is true

    probe.send(
      blockFlowSynchronizer,
      BlockFlowSynchronizer.AddFlowData(
        AVector(dependency),
        DataOrigin.InterClique(brokerStatus.info)
      )
    )
    allProbes.dependencyHandler.expectMsg(
      DependencyHandler.AddFlowData(
        AVector(dependency),
        DataOrigin.InterClique(brokerStatus.info)
      )
    )
    blockFlowSynchronizerActor.requestedDependencyHashes.contains(dependency.hash) is false
  }

  it should "fail over after bounded missing dependency retries" in new BlockFlowSynchronizerV2Fixture {
    val (originBroker, _, originProbe) = addBroker()
    val (_, _, fallbackProbe)          = addBroker()
    originProbe.ignoreMsg { case _: BrokerHandler.SendChainState => true }
    fallbackProbe.ignoreMsg { case _: BrokerHandler.SendChainState => true }
    val selfTips = genChainTips
    val selfTip  = selfTips.head
    val bestTip  = selfTip.copy(weight = selfTip.weight + Weight(1))
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(AVector(bestTip), false),
      originBroker.ref
    )
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfTips)
    originProbe.expectMsg(
      BrokerHandler.GetAncestors(AVector(ChainTipInfo(selfTip.chainIndex, bestTip, selfTip)))
    )

    val syncingChain = blockFlowSynchronizerActor.syncingChains(selfTip.chainIndex).value
    val targetId     = blockFlowSynchronizerActor.activeSyncTarget.value.id
    val root         = genBlockHash(selfTip.chainIndex)
    val missing      = genBlockHash(selfTip.chainIndex)
    val retryPeriod  = blockFlowSynchronizerActor.missingDependencyRetryPeriod
    val now          = TimeStamp.now()
    syncingChain.validating.addOne(root)
    syncingChain.lastValidationProgressAt = now.minusUnsafe(retryPeriod)
    val response = DependencyHandler.MissingDependencies(
      AVector(root),
      AVector(root),
      AVector(missing)
    )

    blockFlowSynchronizerActor.auditMissingDependencies(now)
    allProbes.dependencyHandler.expectMsgType[DependencyHandler.GetMissingDependencies]
    blockFlowSynchronizer ! response
    originProbe.expectMsg(BrokerHandler.DownloadBlocks(AVector(missing)))

    blockFlowSynchronizerActor.auditMissingDependencies(now.plusUnsafe(retryPeriod))
    allProbes.dependencyHandler.expectMsgType[DependencyHandler.GetMissingDependencies]
    blockFlowSynchronizer ! response
    fallbackProbe.expectMsg(BrokerHandler.DownloadBlocks(AVector(missing)))

    blockFlowSynchronizerActor.auditMissingDependencies(
      now.plusUnsafe(retryPeriod.timesUnsafe(2))
    )
    allProbes.dependencyHandler.expectMsgType[DependencyHandler.GetMissingDependencies]
    blockFlowSynchronizer ! response

    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizerActor.deferredSyncTargets.contains(targetId) is true
    blockFlowSynchronizerActor.syncingChains.isEmpty is true
  }

  it should "start the next sync round only if necessary" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    probe.ignoreMsg { case _: BrokerHandler.SendChainState => true }

    val selfChainTips = genChainTips
    val weight        = selfChainTips.head.weight
    val remoteChainTips1 =
      selfChainTips.replace(0, selfChainTips.head.copy(weight = weight + Weight(1)))
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(remoteChainTips1, false),
      brokerActor.ref
    )
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)
    eventually {
      probe.expectMsgPF() { case _: BrokerHandler.GetAncestors => true }
      blockFlowSynchronizerActor.isSyncingUsingV2 is true
    }

    val remoteChainTips2 =
      selfChainTips.replace(0, selfChainTips.head.copy(weight = weight + Weight(2)))
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(remoteChainTips2, false),
      brokerActor.ref
    )
    EventFilter.debug(start = "Clear syncing state and resync", occurrences = 1).intercept {
      blockFlowSynchronizer ! FlowHandler.UpdateChainState(remoteChainTips1)
    }
    eventually {
      probe.expectMsgPF() { case _: BrokerHandler.GetAncestors => true }
      blockFlowSynchronizerActor.isSyncingUsingV2 is true
    }
  }

  it should "try move on" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, _, probe) = addBroker()
    val chainIndex              = ChainIndex.unsafe(0, 0)
    blockFlowSynchronizerActor.isSyncingUsingV2 = true
    val syncingChain = addSyncingChain(chainIndex, 300, brokerActor)
    syncingChain.nextFromHeight = 1

    val selfChainTip = syncingChain.bestTip.copy(weight =
      Weight(syncingChain.bestTip.weight.value.subtract(BigInt(1)))
    )
    val selfChainTips = genChainTips.replace(0, selfChainTip)
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)
    blockProcessed(emptyBlock(blockFlow, chainIndex))
    probe.expectMsg(BrokerHandler.SendChainState(selfChainTips))
    syncingChain.skeletonHeightRange is Some(BlockHeightRange.from(128, 256, 128))
    syncingChain.nextFromHeight is 257
    probe.expectMsg(
      BrokerHandler.GetSkeletons(AVector((chainIndex, syncingChain.skeletonHeightRange.get)))
    )
  }

  it should "calc the from height" in new BlockFlowSynchronizerV2Fixture {
    blockFlowSynchronizerActor.calcFromHeight(ALPH.GenesisHeight) is 1
    (1 to ALPH.MaxGhostUncleAge).foreach { ancestorHeight =>
      blockFlowSynchronizerActor.calcFromHeight(ancestorHeight) is 1
    }
    val number         = nextInt(1, 100)
    val ancestorHeight = ALPH.MaxGhostUncleAge + number
    blockFlowSynchronizerActor.calcFromHeight(ancestorHeight) is number + 1
  }

  it should "handle ancestors response" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val (brokerActor0, _, probe0) = addBroker()
    val (brokerActor1, _, probe1) = addBroker()
    val chainIndex0               = ChainIndex.unsafe(0, 0)
    val chainIndex1               = ChainIndex.unsafe(0, 1)
    addSyncingChain(chainIndex0, BatchSize, brokerActor0)
    addSyncingChain(chainIndex1, BatchSize + 1, brokerActor1)

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateAncestors(AVector((chainIndex0, 0))),
      brokerActor0.ref
    )
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateAncestors(AVector((chainIndex1, 0))),
      brokerActor1.ref
    )
    val syncingChain0 = blockFlowSynchronizerActor.syncingChains(chainIndex0).value
    val task = BlockDownloadTask(
      chainIndex0,
      1,
      BatchSize,
      None,
      Some(syncingChain0.bestTip.hash)
    )
    probe0.expectMsg(BrokerHandler.DownloadBlockTasks(AVector(task)))
    val range = BlockHeightRange.from(BatchSize, BatchSize, BatchSize)
    probe1.expectMsg(BrokerHandler.GetSkeletons(AVector((chainIndex1, range))))
  }

  it should "handle skeleton response" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val (brokerActor, _, probe) = addBroker()
    val chainIndex              = ChainIndex.unsafe(0, 0)
    val syncingChain            = addSyncingChain(chainIndex, 300, brokerActor)
    val heights                 = BlockHeightRange.from(128, 256, 128)
    val headers = AVector.fill(heights.length)(emptyBlock(blockFlow, chainIndex).header)
    val response =
      BlockFlowSynchronizer.UpdateSkeletons(AVector((chainIndex, heights)), AVector(headers))
    blockFlowSynchronizer.tell(response, TestProbe().ref)
    probe.expectNoMessage()

    syncingChain.skeletonHeightRange = Some(heights)
    blockFlowSynchronizer.tell(response, TestProbe().ref)
    syncingChain.skeletonHeightRange.isDefined is true
    probe.expectNoMessage()

    blockFlowSynchronizer.tell(response, brokerActor.ref)
    syncingChain.skeletonHeightRange.isDefined is false
    val tasks = AVector(
      BlockDownloadTask(chainIndex, 1, 128, Some(headers(0))),
      BlockDownloadTask(chainIndex, 129, 256, Some(headers(1)))
    )
    syncingChain.batchIds.toSet is tasks.map(_.id).toSet
    probe.expectMsg(BrokerHandler.DownloadBlockTasks(tasks))
  }

  it should "handle downloaded blocks" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val (brokerActor, brokerStatus, _) = addBroker()
    val dataOrigin                     = DataOrigin.InterClique(brokerStatus.info)
    val chainIndex                     = ChainIndex.unsafe(0, 0)
    blockFlowSynchronizerActor.isSyncingUsingV2 = true
    val syncingChain = addSyncingChain(chainIndex, 200, brokerActor)

    val invalidTask = BlockDownloadTask(chainIndex, 21, 70, None)
    val task0       = BlockDownloadTask(chainIndex, 1, 50, None)
    val task1       = BlockDownloadTask(chainIndex, 51, 100, None)
    val blocks0     = AVector(emptyBlock(blockFlow, chainIndex))
    val blocks1     = AVector(emptyBlock(blockFlow, chainIndex))
    syncingChain.batchIds.addAll(Seq(task0.id, task1.id))
    brokerStatus.requestNum is 0
    brokerStatus.pendingTasks.isEmpty is true
    brokerStatus.addPendingTask(task0)
    brokerStatus.addPendingTask(task1)
    brokerStatus.requestNum is 100
    brokerStatus.pendingTasks.size is 2

    syncingChain.downloadedBlocks.isEmpty is true
    syncingChain.pendingQueue.isEmpty is true
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateBlockDownloaded(AVector((invalidTask, blocks0, true))),
      brokerActor.ref
    )
    syncingChain.downloadedBlocks.isEmpty is true
    syncingChain.pendingQueue.isEmpty is true

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateBlockDownloaded(AVector((task1, blocks1, true))),
      brokerActor.ref
    )
    syncingChain.downloadedBlocks.keys.toSet is Set(task1.id)
    syncingChain.pendingQueue.isEmpty is true
    allProbes.dependencyHandler.expectNoMessage()

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateBlockDownloaded(AVector((task0, blocks0, true))),
      brokerActor.ref
    )
    syncingChain.downloadedBlocks.isEmpty is true
    syncingChain.batchIds.isEmpty is true
    allProbes.dependencyHandler.expectMsg(
      DependencyHandler.AddFlowData(blocks0 ++ blocks1, dataOrigin)
    )
    syncingChain.pendingQueue.isEmpty is true
    syncingChain.validating.toSet is Set(blocks0.head.hash, blocks1.head.hash)
    brokerStatus.requestNum is 0
    brokerStatus.pendingTasks.isEmpty is true
  }

  it should "handle finalized blocks and validate more blocks" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val (brokerActor, brokerStatus, _) = addBroker()
    val dataOrigin                     = DataOrigin.InterClique(brokerStatus.info)
    val chainIndex                     = ChainIndex.unsafe(0, 0)
    blockFlowSynchronizerActor.isSyncingUsingV2 = true

    val syncingChain = addSyncingChain(chainIndex, 200, brokerActor)
    val selfChainTip = syncingChain.bestTip.copy(weight =
      Weight(syncingChain.bestTip.weight.value.subtract(BigInt(1)))
    )
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(genChainTips.replace(0, selfChainTip))
    val blocks = AVector.fill(3)(emptyBlock(blockFlow, chainIndex))
    val block  = blocks(1)
    syncingChain.pendingQueue.contains(block.hash) is false
    syncingChain.validating.addOne(block.hash)

    val remainBlocks = AVector(blocks(0), blocks(2))
    remainBlocks.foreach { block =>
      val downloadedBlock = DownloadedBlock(block, (brokerActor, brokerStatus.info))
      syncingChain.pendingQueue.addOne((block.hash, downloadedBlock))
    }

    blockProcessed(block)
    syncingChain.validating.contains(block.hash) is false
    syncingChain.pendingQueue.contains(block.hash) is false

    remainBlocks.foreach { block =>
      syncingChain.validating.contains(block.hash) is true
      syncingChain.pendingQueue.contains(block.hash) is false
    }
    allProbes.dependencyHandler.expectMsg(DependencyHandler.AddFlowData(remainBlocks, dataOrigin))

    remainBlocks.foreach(blockProcessed)
    syncingChain.validating.isEmpty is true
    syncingChain.pendingQueue.isEmpty is true
    allProbes.dependencyHandler.expectNoMessage()
  }

  it should "attempt to download blocks when necessary" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val (brokerActor, _, probe) = addBroker()
    blockFlowSynchronizerActor.isSyncingUsingV2 = true
    val chainIndex   = ChainIndex.unsafe(0, 0)
    val syncingChain = addSyncingChain(chainIndex, 200, brokerActor)
    syncingChain.nextFromHeight = BatchSize + 1

    val block = emptyBlock(blockFlow, chainIndex)
    blockProcessed(block)
    probe.expectMsgPF() { case BrokerHandler.DownloadBlockTasks(tasks) =>
      tasks is AVector(
        BlockDownloadTask(
          chainIndex,
          BatchSize + 1,
          200,
          None,
          Some(syncingChain.bestTip.hash)
        )
      )
    }
  }

  it should "dispatch block download tasks evenly across multiple peers" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._
    override val configValues: Map[String, Any] = Map(
      ("alephium.broker.broker-num", 1),
      ("alephium.broker.groups", 4),
      ("alephium.network.enable-p2p-v2", true)
    )

    val brokers = Seq.fill(32)(addBroker())
    brokerConfig.chainIndexes.foreach { chainIndex =>
      val syncingChain  = addSyncingChain(chainIndex, Int.MaxValue, brokers.head._1)
      val tasksPerChain = genTasks(chainIndex, 6)
      syncingChain.taskQueue.addAll(tasksPerChain)
      tasksPerChain
    }
    val chainTips = genChainTips.map(tip => tip.copy(height = Int.MaxValue))
    brokers.foreach(_._2.updateTips(chainTips))

    blockFlowSynchronizerActor.downloadBlocks()
    brokers.foreach { broker =>
      broker._3.expectMsgPF() { case msg: BrokerHandler.DownloadBlockTasks =>
        msg.tasks.length is MaxBlocksInFlightPerPeer / BatchSize
        msg.tasks.foreach(_.size is BatchSize)
      }
    }
  }

  it should "pace consecutive block waves to a fast peer" in new BlockFlowSynchronizerV2Fixture {
    val windowSize  = Duration.ofSecondsUnsafe(15)
    var now         = TimeStamp.unsafe(1_000_000)
    val rateLimiter = PacedRateLimiter(FastBlocksPerWindow, windowSize, () => now)
    val (brokerActor, brokerStatus, probe) = addBrokerWithRateLimiter(rateLimiter)
    val chainIndex                         = ChainIndex.unsafe(0, 0)
    val syncingChain                       = addSyncingChain(chainIndex, Int.MaxValue, brokerActor)
    syncingChain.taskQueue.addAll(genTasks(chainIndex, 2))

    blockFlowSynchronizerActor.downloadBlocks()
    val firstWave = probe.expectMsgType[BrokerHandler.DownloadBlockTasks]
    val firstSize = firstWave.tasks.fold(0)(_ + _.size)
    (firstSize > 0) is true
    brokerStatus.requestNum is firstSize
    blockFlowSynchronizerActor.continueDownloadTask.isDefined is true

    val completed = firstWave.tasks.map(task => (task, AVector.empty[Block], true))
    brokerStatus.handleBlockDownloaded(completed)
    blockFlowSynchronizerActor.downloadBlocks()
    probe.expectNoMessage(scala.concurrent.duration.Duration(100, "millis"))

    val spacingMillis = (firstSize.toLong * windowSize.millis - 1L) /
      FastBlocksPerWindow.toLong + 1L
    now = now.plusUnsafe(Duration.ofMillisUnsafe(spacingMillis))
    blockFlowSynchronizerActor.downloadBlocks()
    val secondWave = probe.expectMsgType[BrokerHandler.DownloadBlockTasks]
    val secondSize = secondWave.tasks.fold(0)(_ + _.size)
    secondSize is firstSize
    brokerStatus.requestNum is secondSize
    blockFlowSynchronizerActor.continueDownloadTask is None
  }

  it should "limit the block waves to a legacy peer by its block window" in new BlockFlowSynchronizerV2Fixture {
    val (brokerActor, brokerStatus, probe) = addBroker()
    val chainIndex                         = ChainIndex.unsafe(0, 0)
    val syncingChain                       = addSyncingChain(chainIndex, Int.MaxValue, brokerActor)
    syncingChain.taskQueue.addAll(genTasks(chainIndex, 20))

    // Each wave is limited by the blocks in flight, and all waves together by the window.
    val waveNum = LegacyBlocksPerWindow / MaxBlocksInFlightPerPeer
    blockFlowSynchronizerActor.downloadBlocks()
    (0 until waveNum).foreach { _ =>
      val wave     = probe.expectMsgType[BrokerHandler.DownloadBlockTasks]
      val waveSize = wave.tasks.fold(0)(_ + _.size)
      waveSize is MaxBlocksInFlightPerPeer
      brokerStatus.requestNum is waveSize

      val completed = wave.tasks.map(task => (task, AVector.empty[Block], true))
      blockFlowSynchronizer.tell(
        BlockFlowSynchronizer.UpdateBlockDownloaded(completed),
        brokerActor.ref
      )
    }
    (waveNum * MaxBlocksInFlightPerPeer + SyncState.BatchSize > LegacyBlocksPerWindow) is true
    probe.expectNoMessage()
    brokerStatus.requestNum is 0
    blockFlowSynchronizerActor.continueDownloadTask.isDefined is true
  }

  it should "collect tasks in order of task size" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    override val configValues: Map[String, Any] = Map(
      ("alephium.broker.broker-num", 1),
      ("alephium.broker.groups", 4),
      ("alephium.network.enable-p2p-v2", true)
    )

    val (brokerActor, brokerStatus, probe) = addBroker()
    val maxTaskSize                        = 20
    val allChains = brokerConfig.chainIndexes.mapWithIndex { case (chainIndex, index) =>
      val syncingChain  = SyncStatePerChain(chainIndex, chainTipGen.sample.get, brokerActor)
      val tasksPerChain = genTasks(chainIndex, maxTaskSize).dropRight(index)
      syncingChain.taskQueue.addAll(tasksPerChain)
      (syncingChain, tasksPerChain)
    }
    allChains.shuffle().foreach { case (chain, _) => addSyncingChain(chain) }
    val chainTips = genChainTips.map(tip => tip.copy(height = Int.MaxValue))
    brokerStatus.updateTips(chainTips)

    val allTasks = allChains
      .sortBy(_._2.length)
      .reverse
      .map(_._2.head)
      .slice(0, MaxBlocksInFlightPerPeer / BatchSize)
    blockFlowSynchronizerActor.downloadBlocks()
    probe.expectMsgPF() { case BrokerHandler.DownloadBlockTasks(tasks) => tasks is allTasks }
  }

  it should "handle missed blocks" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val chainIndex                            = ChainIndex.unsafe(0, 0)
    val (brokerActor0, brokerStatus0, probe0) = addBroker()
    val syncingChain = addSyncingChain(chainIndex, Int.MaxValue, brokerActor0)
    val task = BlockDownloadTask(chainIndex, 1, 50, Some(emptyBlock(blockFlow, chainIndex).header))

    syncingChain.batchIds.addOne(task.id)
    syncingChain.taskQueue.addOne(task)
    blockFlowSynchronizerActor.downloadBlocks()
    probe0.expectMsg(BrokerHandler.DownloadBlockTasks(AVector(task)))
    syncingChain.taskQueue.isEmpty is true

    val (brokerActor1, brokerStatus1, probe1) = addBroker()
    brokerStatus1.updateTips(AVector(syncingChain.bestTip))

    brokerStatus0.missedBlocks.isEmpty is true
    brokerStatus1.missedBlocks.isEmpty is true
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateBlockDownloaded(AVector((task, AVector.empty, false))),
      brokerActor0.ref
    )
    brokerStatus0.missedBlocks.size is 1
    brokerStatus0.missedBlocks(chainIndex).toSet is Set(task.id)
    brokerStatus1.missedBlocks.isEmpty is true
    probe1.expectMsg(BrokerHandler.DownloadBlockTasks(AVector(task)))

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateBlockDownloaded(AVector((task, AVector.empty, true))),
      brokerActor1.ref
    )
    syncingChain.isSkeletonFilled is true
    brokerStatus0.missedBlocks.isEmpty is true
  }

  it should "resync if the origin peer is bad" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val chainIndex                            = ChainIndex.unsafe(0, 0)
    val (brokerActor0, brokerStatus0, probe0) = addBroker()
    val selfChainTips                         = genChainTips
    val bestChainTips =
      selfChainTips.replace(0, selfChainTips(0).copy(weight = selfChainTips(0).weight + Weight(1)))
    val syncingChain = addSyncingChain(chainIndex, Int.MaxValue, brokerActor0)
    val task = BlockDownloadTask(chainIndex, 1, 50, Some(emptyBlock(blockFlow, chainIndex).header))

    syncingChain.batchIds.addOne(task.id)
    brokerStatus0.updateTips(bestChainTips)
    blockFlowSynchronizerActor.isSyncingUsingV2 = true
    selfChainTips.foreach(tip => blockFlowSynchronizerActor.selfChainTips(tip.chainIndex) = tip)
    syncingChain.taskQueue.addOne(task)

    blockFlowSynchronizerActor.downloadBlocks()
    probe0.expectMsg(BrokerHandler.DownloadBlockTasks(AVector(task)))
    syncingChain.taskQueue.isEmpty is true
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(bestChainTips, false),
      brokerActor0.ref
    )

    val (brokerActor1, brokerStatus1, probe1) = addBroker()
    brokerStatus1.updateTips(bestChainTips)

    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateBlockDownloaded(AVector((task, AVector.empty, false))),
      brokerActor0.ref
    )
    probe1.expectMsg(BrokerHandler.DownloadBlockTasks(AVector(task)))

    val listener = TestProbe()
    system.eventStream.subscribe(listener.ref, classOf[MisbehaviorManager.Misbehavior])
    watch(brokerActor0.ref)

    EventFilter.debug(start = "Clear syncing state and resync", occurrences = 1).intercept {
      blockFlowSynchronizer.tell(
        BlockFlowSynchronizer.UpdateBlockDownloaded(AVector((task, AVector.empty, false))),
        brokerActor1.ref
      )
    }

    listener.expectMsg(MisbehaviorManager.InvalidFlowData(brokerStatus0.info.address))
    expectTerminated(brokerActor0.ref)
    syncingChain.isSkeletonFilled is false
    syncingChain.taskQueue.head is task
    blockFlowSynchronizerActor.getBrokerStatus(brokerActor0).isEmpty is true
    blockFlowSynchronizerActor.getBrokerStatus(brokerActor1).isDefined is true
    blockFlowSynchronizerActor.syncingChains(chainIndex).value.originBroker is brokerActor1
  }

  it should "check missed blocks from all connected nodes" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val Seq(broker0, broker1, broker2) = Seq.fill(3)(addBroker(P2PV2))
    val chainIndex                     = ChainIndex.unsafe(0, 0)
    val syncingChain                   = addSyncingChain(chainIndex, 5, broker0._1)
    val bestTips                       = AVector(syncingChain.bestTip)
    val batchId                        = BlockBatch(0, 5)

    blockFlowSynchronizerActor.allV2BrokersMissBlocks(chainIndex, batchId) is false
    broker0._2.addMissedBlocks(chainIndex, batchId)
    blockFlowSynchronizerActor.allV2BrokersMissBlocks(chainIndex, batchId) is true

    broker1._2.updateTips(bestTips)
    blockFlowSynchronizerActor.allV2BrokersMissBlocks(chainIndex, batchId) is false
    broker1._2.addMissedBlocks(chainIndex, batchId)
    blockFlowSynchronizerActor.allV2BrokersMissBlocks(chainIndex, batchId) is true

    broker2._2.updateTips(bestTips)
    blockFlowSynchronizerActor.allV2BrokersMissBlocks(chainIndex, batchId) is false
    broker2._2.addMissedBlocks(chainIndex, batchId)
    blockFlowSynchronizerActor.allV2BrokersMissBlocks(chainIndex, batchId) is true
  }

  it should "resync if the origin peer is terminated" in new BlockFlowSynchronizerV2Fixture {
    val chainIndex                = ChainIndex.unsafe(0, 0)
    val brokers                   = Seq.fill(2)(addBroker())
    val (brokerActor0, _, _)      = brokers(0)
    val (brokerActor1, _, probe1) = brokers(1)
    val chainTips0                = genChainTips
    val chainTips1 =
      chainTips0.replace(0, chainTips0(0).copy(weight = chainTips0(0).weight + Weight(1)))
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(chainTips0, false),
      brokerActor0.ref
    )
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(chainTips1, false),
      brokerActor1.ref
    )

    val selfTips = chainTips0.replace(
      0,
      chainTips0(0).copy(weight = Weight(chainTips0(0).weight.value - BigInt(1)))
    )
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfTips)
    blockFlowSynchronizerActor.isSyncingUsingV2 is true
    blockFlowSynchronizerActor.syncingChains(chainIndex).value.originBroker is brokerActor1
    blockFlowSynchronizerActor.bestChainTips(chainIndex).value._1 is brokerActor1

    probe1.ref ! PoisonPill
    eventually {
      blockFlowSynchronizerActor.getBrokerStatus(brokerActor1).isEmpty is true
      blockFlowSynchronizerActor.syncingChains(chainIndex).value.originBroker is brokerActor0
      blockFlowSynchronizerActor.bestChainTips(chainIndex).value._1 is brokerActor0
    }
  }

  it should "reschedule download tasks if the peer is terminated" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val chainIndex                            = ChainIndex.unsafe(0, 0)
    val brokers                               = Seq.fill(2)(addBroker())
    val (_, brokerStatus0, probe0)            = brokers(0)
    val (brokerActor1, brokerStatus1, probe1) = brokers(1)
    val syncingChain = addSyncingChain(chainIndex, Int.MaxValue, brokerActor1)
    brokerStatus1.requestNum = MaxBlocksInFlightPerPeer
    brokerStatus0.updateTips(AVector(syncingChain.bestTip))
    blockFlowSynchronizerActor.isSyncingUsingV2 = true

    val task = BlockDownloadTask(chainIndex, 1, 50, Some(emptyBlock(blockFlow, chainIndex).header))
    syncingChain.taskQueue.addOne(task)
    syncingChain.batchIds.addOne(task.id)
    blockFlowSynchronizerActor.downloadBlocks()
    probe0.expectMsg(BrokerHandler.DownloadBlockTasks(AVector(task)))
    probe1.expectNoMessage()
    brokerStatus1.requestNum = 0

    probe0.ref ! PoisonPill
    eventually(probe1.expectMsg(BrokerHandler.DownloadBlockTasks(AVector(task))))
  }

  it should "resync if an invalid block is received" in new BlockFlowSynchronizerV2Fixture {
    val chainIndex                            = ChainIndex.unsafe(0, 0)
    val selfChainTips                         = genChainTips
    val (brokerActor0, brokerStatus0, probe0) = addBroker()
    val (brokerActor1, _, probe1)             = addBroker()
    val broker0ChainTips =
      selfChainTips.replace(0, selfChainTips(0).copy(weight = selfChainTips(0).weight + Weight(1)))

    probe0.send(
      blockFlowSynchronizer,
      BlockFlowSynchronizer.UpdateChainState(broker0ChainTips, false)
    )
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)
    blockFlowSynchronizerActor.isSyncingUsingV2 is true
    blockFlowSynchronizerActor.syncingChains.size is 1
    blockFlowSynchronizerActor.syncingChains(chainIndex).value.originBroker is brokerActor0

    val broker1ChainTips =
      selfChainTips.replace(0, selfChainTips(0).copy(weight = selfChainTips(0).weight + Weight(2)))
    probe1.send(
      blockFlowSynchronizer,
      BlockFlowSynchronizer.UpdateChainState(broker1ChainTips, false)
    )
    val targetId = blockFlowSynchronizerActor.activeSyncTarget.value.id
    val block    = emptyBlock(blockFlow, chainIndex)
    blockFlowSynchronizerActor.syncingChains(chainIndex).value.validating.addOne(block.hash)
    blockFlowSynchronizer ! ChainHandler.InvalidFlowData(
      block,
      DataOrigin.InterClique(brokerStatus0.info)
    )
    blockFlowSynchronizerActor.invalidSyncTargets.contains(targetId) is true
    blockFlowSynchronizerActor.isSyncingUsingV2 is true
    blockFlowSynchronizerActor.syncingChains.size is 1
    blockFlowSynchronizerActor.syncingChains(chainIndex).value.originBroker is brokerActor1
  }

  it should "not invalidate the sync target for an invalid block from a helper" in new BlockFlowSynchronizerV2Fixture {
    val chainIndex                     = ChainIndex.unsafe(0, 0)
    val selfChainTips                  = genChainTips
    val (originBroker, _, originProbe) = addBroker()
    val (_, helperBrokerStatus, _)     = addBroker()
    val originChainTips = selfChainTips.replace(
      0,
      selfChainTips(0).copy(weight = selfChainTips(0).weight + Weight(1))
    )

    originProbe.send(
      blockFlowSynchronizer,
      BlockFlowSynchronizer.UpdateChainState(originChainTips, false)
    )
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips)
    blockFlowSynchronizerActor.isSyncingUsingV2 is true
    blockFlowSynchronizerActor.syncingChains(chainIndex).value.originBroker is originBroker

    val targetId = blockFlowSynchronizerActor.activeSyncTarget.value.id
    val block    = emptyBlock(blockFlow, chainIndex)
    blockFlowSynchronizerActor.syncingChains(chainIndex).value.validating.addOne(block.hash)
    blockFlowSynchronizer ! ChainHandler.InvalidFlowData(
      block,
      DataOrigin.InterClique(helperBrokerStatus.info)
    )

    blockFlowSynchronizerActor.invalidSyncTargets.contains(targetId) is false
    blockFlowSynchronizerActor.activeSyncTarget.value.id is targetId
    blockFlowSynchronizerActor.syncingChains(chainIndex).value.originBroker is originBroker
  }

  it should "ignore stale validation events from an earlier sync state" in new BlockFlowSynchronizerV2Fixture {
    val chainIndex                      = ChainIndex.unsafe(0, 0)
    val (originBroker, originStatus, _) = addBroker()
    val syncingChain                    = addSyncingChain(chainIndex, 10, originBroker)
    val staleBlock                      = emptyBlock(blockFlow, chainIndex)
    blockFlowSynchronizerActor.isSyncingUsingV2 = true

    blockFlowSynchronizerActor.onBlockProcessedV2(
      ChainHandler.InvalidFlowData(staleBlock, DataOrigin.InterClique(originStatus.info))
    )

    blockFlowSynchronizerActor.isSyncingUsingV2 is true
    blockFlowSynchronizerActor.syncingChains(chainIndex).value is syncingChain
  }

  it should "check if the node is synced" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._
    blockFlowSynchronizerActor.isSynced is true

    val chainIndex0         = ChainIndex.unsafe(0, 0)
    val chainIndex1         = ChainIndex.unsafe(0, 1)
    val (broker, status, _) = addBroker()
    val chain0              = addSyncingChain(chainIndex0, 10, broker)
    val chain1              = addSyncingChain(chainIndex1, 10, broker)
    blockFlowSynchronizerActor.isSynced is false

    blockFlowSynchronizerActor.selfChainTips(chainIndex0) = chain0.bestTip
    blockFlowSynchronizerActor.isSynced is false
    blockFlowSynchronizerActor.selfChainTips(chainIndex1) = chain1.bestTip
    blockFlowSynchronizerActor.isSynced is true

    blockFlowSynchronizerActor.selfChainTips(chainIndex1) =
      chain1.bestTip.copy(weight = Weight(chain1.bestTip.weight.value.subtract(1)))
    blockFlowSynchronizerActor.isSynced is false

    chain1.nextFromHeight = 1
    chain1.skeletonHeightRange = Some(BlockHeightRange(1, 10, 1))
    chain1.batchIds.addOne(BlockBatch(1, 10))
    val block = emptyBlock(blockFlow, chainIndex1)
    chain1.pendingQueue.addOne(block.hash -> DownloadedBlock(block, (broker, status.info)))
    blockFlowSynchronizerActor.isSynced is false

    chain1.nextFromHeight = 11
    blockFlowSynchronizerActor.isSynced is false
    chain1.skeletonHeightRange = None
    blockFlowSynchronizerActor.isSynced is false
    chain1.batchIds.clear()
    blockFlowSynchronizerActor.isSynced is false
    chain1.pendingQueue.clear()
    blockFlowSynchronizerActor.isSynced is true
    chain1.validating.addOne(block.hash)
    blockFlowSynchronizerActor.isSynced is false
    chain1.handleFinalizedBlock(block.hash)
    blockFlowSynchronizerActor.isSynced is true
  }

  it should "continue to download blocks" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val chainIndex                   = ChainIndex.unsafe(0, 0)
    val (brokerActor, status, probe) = addBroker()
    val syncingChain                 = addSyncingChain(chainIndex, Int.MaxValue, brokerActor)
    val task = BlockDownloadTask(chainIndex, 1, 50, Some(emptyBlock(blockFlow, chainIndex).header))

    syncingChain.batchIds.addOne(task.id)
    syncingChain.taskQueue.addOne(task)
    blockFlowSynchronizerActor.continueDownloadTask is None
    probe.expectNoMessage()

    status.requestNum = MaxBlocksInFlightPerPeer
    blockFlowSynchronizer ! BlockFlowSynchronizer.ContinueDownload
    probe.expectNoMessage()
    blockFlowSynchronizerActor.continueDownloadTask.isDefined is true

    status.requestNum = 0
    blockFlowSynchronizer ! BlockFlowSynchronizer.ContinueDownload
    probe.expectMsg(BrokerHandler.DownloadBlockTasks(AVector(task)))
    blockFlowSynchronizerActor.continueDownloadTask is None
  }

  it should "wake pending downloads when a peer reports an eligible chain tip" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    val chainIndex                                = ChainIndex.unsafe(0, 0)
    val (originBroker, originStatus, originProbe) = addBroker()
    val (_, _, helperProbe)                       = addBroker()
    val syncingChain = addSyncingChain(chainIndex, Int.MaxValue, originBroker)
    val task = BlockDownloadTask(chainIndex, 1, 50, Some(emptyBlock(blockFlow, chainIndex).header))
    syncingChain.taskQueue.addOne(task)
    originStatus.requestNum = MaxBlocksInFlightPerPeer
    blockFlowSynchronizerActor.isSyncingUsingV2 = true

    blockFlowSynchronizerActor.downloadBlocks()
    blockFlowSynchronizerActor.continueDownloadTask.isDefined is true
    originProbe.expectNoMessage(scala.concurrent.duration.Duration(100, "millis"))
    helperProbe.expectNoMessage(scala.concurrent.duration.Duration(100, "millis"))

    helperProbe.send(
      blockFlowSynchronizer,
      BlockFlowSynchronizer.UpdateChainState(AVector(syncingChain.bestTip), false)
    )
    helperProbe.expectMsg(BrokerHandler.DownloadBlockTasks(AVector(task)))
    blockFlowSynchronizerActor.continueDownloadTask is None
  }

  it should "retry when the pending task fits in the sliding window" in new BlockFlowSynchronizerV2Fixture {
    import SyncState._

    var now            = TimeStamp.unsafe(1_000_000)
    val windowSize     = Duration.ofMillisUnsafe(1000)
    val rateLimiter    = SlidingWindowRateLimiter(FastBlocksPerWindow, windowSize, () => now)
    val (broker, _, _) = addBrokerWithRateLimiter(rateLimiter)
    val chainIndex     = ChainIndex.unsafe(0, 0)
    val syncingChain   = addSyncingChain(chainIndex, Int.MaxValue, broker)
    val task = BlockDownloadTask(
      chainIndex,
      1,
      1,
      Some(emptyBlock(blockFlow, chainIndex).header)
    )
    syncingChain.taskQueue.addOne(task)

    rateLimiter.tryRequest(1) is true
    now = now.plusUnsafe(Duration.ofMillisUnsafe(500))
    rateLimiter.tryRequest(FastBlocksPerWindow - 1) is true
    blockFlowSynchronizerActor.continueDownloadDelay() is Duration.ofMillisUnsafe(500)

    now = now.plusUnsafe(Duration.ofMillisUnsafe(500))
    blockFlowSynchronizerActor.continueDownloadDelay() is Duration.zero
  }

  it should "handle block announcements properly when syncing using v2" in new BlockFlowSynchronizerV2Fixture {
    blockFlowSynchronizerActor.isNodeSynced is false

    val (brokerActor, _, probe) = addBroker()
    blockFlowSynchronizerActor.isSyncingUsingV2 is false
    val blockHash = BlockHash.generate
    probe.send(blockFlowSynchronizer, BlockFlowSynchronizer.BlockAnnouncement(blockHash))
    probe.expectMsg(BrokerHandler.DownloadBlocks(AVector(blockHash)))

    blockFlowSynchronizerActor.isSyncingUsingV2 = true
    probe.send(blockFlowSynchronizer, BlockFlowSynchronizer.BlockAnnouncement(blockHash))
    probe.expectNoMessage()

    val chainTips = genChainTips
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(chainTips)
    probe.expectMsgPF() { case _: BrokerHandler.SendChainState => true }
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(chainTips, false),
      brokerActor.ref
    )
    eventually(blockFlowSynchronizerActor.isNearSynced is true)
    probe.send(blockFlowSynchronizer, BlockFlowSynchronizer.BlockAnnouncement(blockHash))
    probe.expectMsg(BrokerHandler.DownloadBlocks(AVector(blockHash)))
  }

  it should "check if the node is near synced" in new BlockFlowSynchronizerV2Fixture {
    blockFlowSynchronizerActor.isNearSynced is false

    blockFlowSynchronizerActor.selfChainTips.isEmpty is true
    blockFlowSynchronizerActor.bestChainTips.isEmpty is true
    val selfChainTips0 = genChainTips.map(chainTip => chainTip.copy(height = 10))
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips0)
    blockFlowSynchronizerActor.selfChainTips.isEmpty is false
    blockFlowSynchronizerActor.isNearSynced is false

    val (brokerActor0, _, _) = addBroker()
    blockFlowSynchronizerActor.selfChainTips.reset()
    val bestChainTips0 =
      genChainTips.map(chainTip => chainTip.copy(height = 100, weight = Weight(0)))
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(bestChainTips0, false),
      brokerActor0.ref
    )

    blockFlowSynchronizerActor.selfChainTips.isEmpty is true
    blockFlowSynchronizerActor.bestChainTips.isEmpty is false
    blockFlowSynchronizerActor.isNearSynced is false

    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips0)
    blockFlowSynchronizerActor.selfChainTips.isEmpty is false
    blockFlowSynchronizerActor.isNearSynced is false

    val index          = nextInt(selfChainTips0.length - 1)
    val chainTip       = selfChainTips0(index)
    val selfChainTips1 = selfChainTips0.replace(index, chainTip.copy(height = 60))
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips1)
    blockFlowSynchronizerActor.isNearSynced is false

    val selfChainTips2 = selfChainTips0.map(chainTip => chainTip.copy(height = 60))
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips2)
    blockFlowSynchronizerActor.isNearSynced is true

    val selfChainTips3 = selfChainTips0.map(chainTip => chainTip.copy(height = 110))
    blockFlowSynchronizer ! FlowHandler.UpdateChainState(selfChainTips3)
    blockFlowSynchronizerActor.isNearSynced is true

    val bestChainTips1 =
      bestChainTips0.map(chainTip => chainTip.copy(height = 170, weight = Weight(1)))
    blockFlowSynchronizer.tell(
      BlockFlowSynchronizer.UpdateChainState(bestChainTips1, false),
      brokerActor0.ref
    )
    blockFlowSynchronizerActor.isNearSynced is false
  }

  behavior of "SyncStatePerChain"

  trait SyncStatePerChainFixture extends Fixture {
    import BrokerStatusTracker.BrokerActor
    import SyncState._

    val originBroker: BrokerActor  = ActorRefT(TestProbe().ref)
    val brokerInfo                 = brokerInfoGen.sample.get
    val chainIndex                 = ChainIndex.unsafe(0, 0)
    val invalidBroker: BrokerActor = ActorRefT(TestProbe().ref)

    def newState(bestHeight: Int = MaxQueueSize): SyncStatePerChain = {
      val chainTip = chainTipGen.sample.get.copy(height = bestHeight)
      SyncStatePerChain(chainIndex, chainTip, originBroker)
    }
  }

  it should "get skeleton heights" in new SyncStatePerChainFixture {
    import SyncState._

    val bestHeight0 = BatchSize + 1
    val state0      = newState(bestHeight0)
    state0.initSkeletonHeights(state0.originBroker, 2) is None
    state0.taskQueue.dequeue().id is BlockBatch(2, bestHeight0)
    state0.nextFromHeight is bestHeight0 + 1
    state0.skeletonHeightRange is None

    state0.initSkeletonHeights(state0.originBroker, 1).get.heights is AVector(bestHeight0 - 1)
    state0.taskQueue.isEmpty is true
    state0.nextFromHeight is bestHeight0
    state0.skeletonHeightRange.get.heights is AVector(bestHeight0 - 1)
    state0.nextSkeletonHeights(state0.nextFromHeight, MaxQueueSize) is None
    state0.taskQueue.dequeue().id is BlockBatch(bestHeight0, bestHeight0)
    state0.nextFromHeight is bestHeight0 + 1
    state0.skeletonHeightRange is None

    state0.initSkeletonHeights(invalidBroker, 1) is None

    val bestHeight1 = MaxQueueSize
    val state1      = newState(bestHeight1)
    val range       = BlockHeightRange.from(BatchSize, MaxQueueSize, BatchSize)
    state1.initSkeletonHeights(state0.originBroker, 1) is Some(range)
    state1.taskQueue.isEmpty is true
    state1.nextFromHeight is bestHeight1 + 1
    state1.skeletonHeightRange is Some(range)

    1.until(bestHeight1 - BatchSize, BatchSize).zipWithIndex.foreach { case (fromHeight, index) =>
      val expectedRange =
        BlockHeightRange.from(range.from + range.step * index, range.to, range.step)
      state1.nextSkeletonHeights(fromHeight, MaxQueueSize) is Some(expectedRange)
      state1.taskQueue.isEmpty is true
      state1.nextFromHeight is bestHeight1 + 1
      state1.skeletonHeightRange is Some(expectedRange)
    }

    (BatchSize + 1).until(MaxQueueSize, BatchSize).zipWithIndex.foreach { case (size, index) =>
      val expectedRange =
        BlockHeightRange.from(range.from, range.from + range.step * index, range.step)
      state1.nextSkeletonHeights(1, size) is Some(expectedRange)
      state1.taskQueue.isEmpty is true
      state1.nextFromHeight is size
      state1.skeletonHeightRange is Some(expectedRange)
    }

    state1.nextSkeletonHeights(bestHeight1 - BatchSize + 1, MaxQueueSize) is None
    state1.nextFromHeight is bestHeight1 + 1
    state1.skeletonHeightRange.isEmpty is true
    state1.taskQueue.toSeq is Seq(
      BlockDownloadTask(
        chainIndex,
        bestHeight1 - BatchSize + 1,
        bestHeight1,
        None,
        Some(state1.bestTip.hash)
      )
    )
  }

  it should "handle skeleton headers" in new SyncStatePerChainFixture {
    import SyncState._

    val state   = newState()
    val heights = BlockHeightRange.from(128, 512, 128)
    val headers = AVector.fill(4)(emptyBlock(blockFlow, chainIndex).header)
    state.skeletonHeightRange = Some(heights)
    state.taskQueue.isEmpty is true
    state.batchIds.isEmpty is true

    state.onSkeletonFetched(invalidBroker, heights, headers)
    state.skeletonHeightRange is Some(heights)
    state.taskQueue.isEmpty is true
    state.batchIds.isEmpty is true

    state.onSkeletonFetched(state.originBroker, heights, headers)
    state.skeletonHeightRange is None
    val tasks = headers.mapWithIndex { case (toHeader, index) =>
      BlockDownloadTask(chainIndex, 128 * index + 1, 128 * (index + 1), Some(toHeader))
    }
    AVector.from(state.taskQueue) is tasks
    state.batchIds.toSet is Set(
      BlockBatch(1, 128),
      BlockBatch(129, 256),
      BlockBatch(257, 384),
      BlockBatch(385, 512)
    )
  }

  it should "get next task" in new SyncStatePerChainFixture {
    import SyncState._

    val state = newState()
    state.isTaskQueueEmpty is true
    val tasks = AVector(
      BlockDownloadTask(chainIndex, 1, 50, None),
      BlockDownloadTask(chainIndex, 51, 100, None)
    )
    state.batchIds.addAll(tasks.map(_.id))
    state.putBack(tasks)
    state.isTaskQueueEmpty is false
    state.taskSize is 2

    state.nextTask(_ => false)
    state.taskSize is 2

    var newTask: Option[BlockDownloadTask] = None
    val handler = (task: BlockDownloadTask) => { newTask = Some(task); true }
    state.nextTask(handler)
    newTask is Some(tasks(0))
    state.taskSize is 1

    state.nextTask(handler)
    newTask is Some(tasks(1))
    state.taskSize is 0
    state.isTaskQueueEmpty is true

    state.nextTask(handler)
    newTask is Some(tasks(1))
  }

  it should "handle downloaded blocks" in new SyncStatePerChainFixture {
    import SyncState._

    val state      = newState()
    val batchId0   = BlockBatch(1, 4)
    val batchId1   = BlockBatch(5, 8)
    val blocks0    = AVector.fill(4)(emptyBlock(blockFlow, chainIndex))
    val blocks1    = AVector.fill(4)(emptyBlock(blockFlow, chainIndex))
    val fromBroker = (state.originBroker, brokerInfo)
    state.batchIds.isEmpty is true

    state.downloadedBlocks.isEmpty is true
    state.onBlockDownloaded(state.originBroker, brokerInfo, batchId0, blocks0)
    state.downloadedBlocks.isEmpty is true

    state.batchIds.addAll(Seq(batchId0, batchId1))
    state.onBlockDownloaded(state.originBroker, brokerInfo, batchId1, blocks1)
    state.batchIds.size is 2
    state.downloadedBlocks.size is 1
    state.pendingQueue.isEmpty is true

    state.onBlockDownloaded(state.originBroker, brokerInfo, batchId0, blocks0)
    state.batchIds.isEmpty is true
    state.downloadedBlocks.isEmpty is true
    val downloadedBlocks = (blocks0 ++ blocks1).map(b => (b.hash, DownloadedBlock(b, fromBroker)))
    state.pendingQueue.toSeq is Seq.from(downloadedBlocks)
  }

  it should "put back tasks to the queue" in new SyncStatePerChainFixture {
    import SyncState._

    val state = newState()
    val orderedTasks = AVector.from(1.to(500, 50)).map { from =>
      BlockDownloadTask(chainIndex, from, from + 50 - 1, None)
    }
    val tasks = orderedTasks.shuffle()
    tasks.length is 10
    val tasks0 = tasks.take(5)
    val tasks1 = tasks.drop(5)

    tasks0.foreach(t => state.batchIds.add(t.id))
    tasks0.foreach(state.putBack(_) is true)
    tasks1.foreach(state.putBack(_) is false)
    tasks0.foreach(state.taskQueue.contains(_) is true)
    tasks1.foreach(state.taskQueue.contains(_) is false)

    tasks1.foreach(t => state.batchIds.add(t.id))
    tasks1.foreach(state.putBack(_) is true)
    AVector.from(state.taskQueue.map(_.id)) is orderedTasks.map(_.id)

    val task = BlockDownloadTask(chainIndex, 1001, 1050, None)
    state.batchIds.add(task.id)
    state.putBack(task) is true
    AVector.from(state.taskQueue.map(_.id)) is (orderedTasks.map(_.id) :+ task.id)
  }

  it should "try to validate more blocks" in new SyncStatePerChainFixture with BlockGenerators {
    import SyncState._

    val state = newState()
    val acc   = mutable.ArrayBuffer.empty[DownloadedBlock]

    state.downloadedBlocks.isEmpty is true
    state.pendingQueue.isEmpty is true
    state.tryValidateMoreBlocks(acc, false)
    acc.isEmpty is true

    val batchId0          = BlockBatch(51, 100)
    val batchId1          = BlockBatch(101, 140)
    val blocks0           = AVector.fill(50)(blockGen(chainIndex).sample.get)
    val blocks1           = AVector.fill(40)(blockGen(chainIndex).sample.get)
    val fromBroker        = (state.originBroker, brokerInfo)
    val downloadedBlocks0 = blocks0.map(b => DownloadedBlock(b, fromBroker))
    val downloadedBlocks1 = blocks1.map(b => DownloadedBlock(b, fromBroker))
    state.batchIds.addAll(Seq(batchId0, batchId1))

    state.onBlockDownloaded(state.originBroker, brokerInfo, batchId0, blocks0)
    state.pendingQueue.size is blocks0.length
    state.tryValidateMoreBlocks(acc, false)
    acc.toSeq is Seq.from(downloadedBlocks0)
    state.validating.size is acc.length
    state.pendingQueue.isEmpty is true

    state.onBlockDownloaded(state.originBroker, brokerInfo, batchId1, blocks1)
    state.pendingQueue.size is blocks1.length
    state.tryValidateMoreBlocks(acc, false)
    acc.toSeq is Seq.from(downloadedBlocks0)
    state.validating.size is acc.length
    state.pendingQueue.size is blocks1.length

    blocks0.foreach(b => state.handleFinalizedBlock(b.hash))
    state.tryValidateMoreBlocks(acc, true)
    acc.toSeq is Seq.from(
      downloadedBlocks0 ++ downloadedBlocks1.take(MaxValidationBlocksWhenSynced)
    )
    state.validating.size is MaxValidationBlocksWhenSynced
    state.pendingQueue.size is blocks1.length - MaxValidationBlocksWhenSynced

    state.tryValidateMoreBlocks(acc, false)
    acc.toSeq is Seq.from(downloadedBlocks0 ++ downloadedBlocks1)
    state.validating.size is blocks1.length
    state.pendingQueue.isEmpty is true
  }

  it should "keep the total number of validating blocks within the limit" in new SyncStatePerChainFixture
    with BlockGenerators {
    import SyncState._

    val state      = newState()
    val fromBroker = (state.originBroker, brokerInfo)
    val downloadedPending = AVector.fill(10) {
      val block = blockGen(chainIndex).sample.get
      DownloadedBlock(block, fromBroker)
    }
    state.validating.addAll(AVector.fill(maxSyncBlocksPerChain - 1)(BlockHash.generate))
    state.pendingQueue.addAll(downloadedPending.map(block => block.block.hash -> block))
    val acc = mutable.ArrayBuffer.empty[DownloadedBlock]

    state.tryValidateMoreBlocks(acc, false)

    acc.size is 1
    state.validating.size is maxSyncBlocksPerChain
    state.pendingQueue.size is downloadedPending.length - 1
  }

  it should "remove finalized blocks" in new SyncStatePerChainFixture {
    import SyncState._

    val state            = newState()
    val batchId          = BlockBatch(51, 100)
    val blocks           = AVector.fill(2)(emptyBlock(blockFlow, chainIndex))
    val fromBroker       = (state.originBroker, brokerInfo)
    val downloadedBlocks = blocks.map(b => DownloadedBlock(b, fromBroker))
    state.batchIds.addOne(batchId)

    state.onBlockDownloaded(state.originBroker, brokerInfo, batchId, blocks)
    state.pendingQueue.size is downloadedBlocks.length

    state.tryValidateMoreBlocks(mutable.ArrayBuffer.empty, false)
    state.validating.size is downloadedBlocks.length
    state.pendingQueue.isEmpty is true

    blocks.foreach { block =>
      state.validating.contains(block.hash) is true
      state.pendingQueue.contains(block.hash) is false
      state.handleFinalizedBlock(block.hash)
      state.validating.contains(block.hash) is false
      state.pendingQueue.contains(block.hash) is false
    }

    state.validating.isEmpty is true
    state.pendingQueue.isEmpty is true
  }

  it should "track stalled validation progress per chain" in new SyncStatePerChainFixture {
    val state  = newState()
    val now    = TimeStamp.now()
    val hashes = Set(BlockHash.generate, BlockHash.generate)
    state.validating.addAll(hashes)
    state.lastValidationProgressAt = now.minusUnsafe(config.network.dependencyExpiryPeriod)

    state.isValidationStalled(now, config.network.dependencyExpiryPeriod) is true
    state.handleFinalizedBlock(hashes.head)
    state.validating.size is 1
    state.isValidationStalled(TimeStamp.now(), config.network.dependencyExpiryPeriod) is false
  }

  it should "try move on" in new SyncStatePerChainFixture with BlockGenerators {
    import SyncState._

    val state = newState(300)
    state.tryMoveOn() is None

    def reset(): Unit = {
      state.nextFromHeight = 1
      state.skeletonHeightRange = None
      state.taskQueue.clear()
      state.validating.clear()
      state.pendingQueue.clear()
    }

    def testMoveOne(range: Option[BlockHeightRange]) = {
      range match {
        case None => state.tryMoveOn() is None
        case Some(range) =>
          state.tryMoveOn() is Some(range)
          state.nextFromHeight is (range.heights.last + 1)
          state.skeletonHeightRange is Some(range)
      }
    }

    reset()
    state.nextFromHeight = state.bestTip.height + 1
    testMoveOne(None)

    reset()
    state.skeletonHeightRange = Some(BlockHeightRange.fromHeight(50))
    testMoveOne(None)

    reset()
    state.taskQueue.addOne(BlockDownloadTask(chainIndex, 1, 50, None))
    testMoveOne(None)

    reset()
    val hashes = Seq.fill(MaxQueueSize / 2 + 1)(BlockHash.generate)
    hashes.foreach(state.validating.add)
    testMoveOne(None)
    state.validating.remove(state.validating.head)
    testMoveOne(Some(BlockHeightRange.from(128, 256, 128)))

    val fromBroker = (state.originBroker, brokerInfo)
    val downloadedBlock = DownloadedBlock(
      blockGen(chainIndex, Gen.const(0), TimeStamp.now()).sample.get,
      fromBroker
    )
    reset()
    hashes.foreach(hash => state.pendingQueue.addOne(hash -> downloadedBlock))
    testMoveOne(None)
    state.pendingQueue.remove(state.pendingQueue.head._1)
    testMoveOne(Some(BlockHeightRange.from(128, 256, 128)))

    reset()
    hashes.view.take(hashes.length / 2 + 1).foreach { hash =>
      state.validating.addOne(hash)
      state.pendingQueue.addOne(hash -> downloadedBlock)
    }
    testMoveOne(None)
    state.pendingQueue.remove(hashes.head)
    state.validating.remove(hashes.head)
    testMoveOne(Some(BlockHeightRange.from(128, 256, 128)))

    reset()
    val batchId = BlockBatch(50, 100)
    state.batchIds.addOne(batchId)
    testMoveOne(None)
    state.downloadedBlocks.addOne((batchId, AVector.empty))
    testMoveOne(Some(BlockHeightRange.from(128, 256, 128)))
  }

  it should "test CircularSelector" in {
    val nums = 0 until 10

    def test(index: Int, num: Int) = {
      var step     = 0
      val selector = new SyncState.CircularSelector[Int](nums, index)
      selector.next { value =>
        step += 1
        value == num
      } is Some(num)
      if (index <= num) {
        step is (num - index + 1)
      } else {
        step is (nums.length - (index - num) + 1)
      }

      step = 0
      selector.next { value =>
        step += 1
        value == 10
      } is None
      step is 10
    }

    forAll(Gen.choose(0, 9)) { index =>
      forAll(Gen.choose(0, 9)) { num =>
        test(index, num)
      }
    }
  }
}
