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

package org.alephium.flow.validation

import scala.collection.mutable

import org.apache.pekko.util.ByteString

import org.alephium.crypto.{ED25519, ED25519PublicKey, SecP256R1, SecP256R1PublicKey}
import org.alephium.flow.core.{BlockFlow, BlockFlowGroupView, FlowUtils}
import org.alephium.flow.model.MempoolTxMetadata
import org.alephium.io.IOResult
import org.alephium.protocol.{ALPH, Hash, PublicKey, SignatureSchema}
import org.alephium.protocol.config.{GroupConfig, NetworkConfig}
import org.alephium.protocol.model._
import org.alephium.protocol.vm.{InvalidSignature => _, OutOfGas => VMOutOfGas, _}
import org.alephium.util.{AVector, EitherF, TimeStamp, U256}

// scalastyle:off number.of.methods file.size.limit
trait TxValidation {
  import ValidationStatus._
  import TxValidation.{MempoolTxValidationContext, PreScriptValidation}

  implicit def groupConfig: GroupConfig
  implicit def networkConfig: NetworkConfig
  implicit def logConfig: LogConfig

  private def prepareTxTemplate(
      tx: TransactionTemplate,
      chainIndex: ChainIndex,
      groupView: BlockFlowGroupView[WorldState.Cached],
      blockEnv: BlockEnv
  ): TxValidationResult[MempoolTxValidationContext] = {
    tx.unsigned.scriptOpt match {
      case Some(script) =>
        prepareScriptTxTemplate(tx, script, chainIndex, groupView, blockEnv)
      case None =>
        prepareNonScriptTxTemplate(tx, chainIndex, groupView, blockEnv)
    }
  }

  private def prepareScriptTxTemplate(
      tx: TransactionTemplate,
      script: StatefulScript,
      chainIndex: ChainIndex,
      groupView: BlockFlowGroupView[WorldState.Cached],
      blockEnv: BlockEnv
  ): TxValidationResult[MempoolTxValidationContext] = {
    for {
      preOutputs <- fromGetPreOutputs(groupView.getPreAssetOutputs(tx.unsigned.inputs))
      failedTx <- FlowUtils
        .convertFailedScriptTx(preOutputs, tx, script)
        .toRight(Right(InvalidRemainingBalancesForFailedScriptTx))
      _ <- checkStateless(
        chainIndex,
        failedTx,
        checkDoubleSpending = true,
        blockEnv.getHardFork(),
        isCoinbase = false
      )
    } yield MempoolTxValidationContext(
      tx.id,
      chainIndex,
      groupView,
      blockEnv,
      preOutputs,
      failedTx
    )
  }

  private def validatePreparedScriptTxTemplate(
      tx: TransactionTemplate,
      script: StatefulScript,
      context: MempoolTxValidationContext
  ): TxValidationResult[MempoolTxMetadata] = {
    val txIndex = 0 // Always 0 for tx template validation
    for {
      _ <- checkStatefulExceptTxScript(
        context.statelessTx,
        context.blockEnv,
        context.preOutputs.as[TxOutput],
        None,
        txIndex
      )
      _ <- validateSuccessfulScriptTxTemplate(
        tx,
        script,
        context.chainIndex,
        context.groupView,
        context.blockEnv,
        context.preOutputs,
        txIndex,
        withNewTokenCheck = true
      )
    } yield context.metadata
  }

  // The block assembly sets `withNewTokenCheck` to false. The block validation of the template
  // does this check, and it removes a bad tx without a failure of the full template.
  // scalastyle:off method.length
  def validateSuccessfulScriptTxTemplate(
      tx: TransactionTemplate,
      script: StatefulScript,
      chainIndex: ChainIndex,
      groupView: BlockFlowGroupView[WorldState.Cached],
      blockEnv: BlockEnv,
      preOutputs: AVector[AssetOutput],
      txIndex: Int,
      withNewTokenCheck: Boolean
  ): TxValidationResult[Transaction] = {
    val stagingWorldState = groupView.worldState.staging()
    val scriptBaseGas     = GasCall.scriptBaseGas(script.bytes.length)
    for {
      gasRemaining0 <- fromOption(tx.unsigned.gasAmount.sub(scriptBaseGas), OutOfGas)
      exeResult <- fromExeResult(
        StatefulVM.runTxScript(
          stagingWorldState,
          blockEnv,
          tx,
          preOutputs,
          script,
          gasRemaining0,
          txIndex
        ),
        TxScriptExeFailed.apply
      )
      exeGas       = gasRemaining0.subUnsafe(exeResult.gasBox)
      successfulTx = FlowUtils.convertSuccessfulTx(tx, exeResult)
      _ <- checkStateless(
        chainIndex,
        successfulTx,
        checkDoubleSpending = false,
        blockEnv.getHardFork(),
        isCoinbase = false
      ) // checked already
      checked <- checkStatefulExceptTxScript(
        successfulTx,
        blockEnv,
        preOutputs.as[TxOutput] ++ exeResult.contractPrevOutputs,
        None,
        txIndex
      )
      // The world state of the group view does not have the changes of this tx before the commit
      _ <-
        if (withNewTokenCheck) {
          checkTokenIssuance(
            successfulTx,
            checked.requiredIssuance,
            exeResult.tokenIssuances,
            groupView.worldState,
            blockEnv
          )
        } else {
          validTx(())
        }
      gasRemaining2 <- fromOption(checked.gasRemaining.sub(scriptBaseGas), OutOfGas)
      _             <- fromOption(gasRemaining2.sub(exeGas), TxScriptExeFailed(VMOutOfGas))
    } yield {
      stagingWorldState.commit()
      successfulTx
    }
  }
  // scalastyle:on method.length

  private def prepareNonScriptTxTemplate(
      tx: TransactionTemplate,
      chainIndex: ChainIndex,
      groupView: BlockFlowGroupView[WorldState.Cached],
      blockEnv: BlockEnv
  ): TxValidationResult[MempoolTxValidationContext] = {
    assume(tx.unsigned.scriptOpt.isEmpty)
    val fullTx = FlowUtils.convertNonScriptTx(tx)
    for {
      _ <- checkStateless(
        chainIndex,
        fullTx,
        checkDoubleSpending = true,
        blockEnv.getHardFork(),
        isCoinbase = false
      )
      preOutputs <- fromGetPreOutputs(groupView.getPreAssetOutputs(tx.unsigned.inputs))
    } yield MempoolTxValidationContext(
      tx.id,
      chainIndex,
      groupView,
      blockEnv,
      preOutputs,
      fullTx
    )
  }

  private def validatePreparedNonScriptTxTemplate(
      context: MempoolTxValidationContext
  ): TxValidationResult[MempoolTxMetadata] = {
    checkStateful(
      context.chainIndex,
      context.statelessTx,
      context.groupView.worldState,
      context.preOutputs.as[TxOutput],
      None,
      context.blockEnv,
      0 // Always 0 for tx template validation
    ).map(_ => context.metadata)
  }

  private[flow] def prepareMempoolTxTemplate(
      tx: TransactionTemplate,
      flow: BlockFlow
  ): TxValidationResult[MempoolTxValidationContext] = {
    for {
      chainIndex <- getChainIndex(tx)
      blockEnv   <- from(flow.getDryrunBlockEnv(chainIndex))
      groupView  <- from(flow.getMutableGroupViewIncludePool(chainIndex.from))
      context    <- prepareTxTemplate(tx, chainIndex, groupView, blockEnv)
    } yield context
  }

  private[flow] def validatePreparedMempoolTxTemplate(
      tx: TransactionTemplate,
      context: MempoolTxValidationContext
  ): TxValidationResult[MempoolTxMetadata] = {
    assume(tx.id == context.txId)
    tx.unsigned.scriptOpt match {
      case Some(script) => validatePreparedScriptTxTemplate(tx, script, context)
      case None         => validatePreparedNonScriptTxTemplate(context)
    }
  }

  def validateMempoolTxTemplate(
      tx: TransactionTemplate,
      flow: BlockFlow
  ): TxValidationResult[Unit] = {
    for {
      context <- prepareMempoolTxTemplate(tx, flow)
      _       <- validatePreparedMempoolTxTemplate(tx, context)
    } yield ()
  }

  def validateTxOnlyForTest(
      tx: Transaction,
      flow: BlockFlow,
      hardForkOpt: Option[HardFork]
  ): TxValidationResult[Unit] = {
    for {
      chainIndex <- getChainIndex(tx)
      blockEnv   <- from(flow.getDryrunBlockEnv(chainIndex))
      hardFork = hardForkOpt.getOrElse(blockEnv.hardFork)
      groupView <- from(flow.getMutableGroupViewForTxHandling(chainIndex.from, hardFork))
      _ <- validateTx(
        tx,
        chainIndex,
        groupView,
        hardForkOpt.map(hardFork => blockEnv.copy(hardFork = hardFork)).getOrElse(blockEnv),
        None,
        checkDoubleSpending = true,
        0 // Always 0 for tx template validation
      )
    } yield ()
  }

  private[validation] def validateTx(
      tx: Transaction,
      chainIndex: ChainIndex,
      groupView: BlockFlowGroupView[WorldState.Cached],
      blockEnv: BlockEnv,
      coinbaseNetReward: Option[U256],
      checkDoubleSpending: Boolean, // for block txs, this has been checked in block validation
      txIndex: Int
  ): TxValidationResult[Unit] = {
    for {
      _ <- checkStateless(
        chainIndex,
        tx,
        checkDoubleSpending,
        blockEnv.getHardFork(),
        isCoinbase = coinbaseNetReward.nonEmpty
      )
      preOutputs <- fromGetPreOutputs(groupView.getPreOutputs(tx, blockEnv.newOutputRefCache))
      _ <- checkStateful(
        chainIndex,
        tx,
        groupView.worldState,
        preOutputs,
        coinbaseNetReward,
        blockEnv,
        txIndex
      )
    } yield ()
  }

  protected def fromGetPreOutputs[Output <: TxOutput](
      getPreOutputs: IOResult[Option[AVector[Output]]]
  ): TxValidationResult[AVector[Output]] = {
    getPreOutputs match {
      case Right(Some(outputs)) => Right(outputs)
      case Right(None)          => Left(Right(NonExistInput))
      case Left(error)          => Left(Left(error))
    }
  }

  def checkBlockTx(
      chainIndex: ChainIndex,
      tx: Transaction,
      groupView: BlockFlowGroupView[WorldState.Cached],
      blockEnv: BlockEnv,
      coinbaseNetReward: Option[U256],
      txIndex: Int
  ): TxValidationResult[Unit] = {
    for {
      _ <- validateTx(
        tx,
        chainIndex,
        groupView,
        blockEnv,
        coinbaseNetReward,
        // checkDoubleSpending is false as it has been checked in block validation
        checkDoubleSpending = false,
        txIndex
      )
    } yield ()
  }

  protected[validation] def checkStateless(
      chainIndex: ChainIndex,
      tx: Transaction,
      checkDoubleSpending: Boolean,
      hardFork: HardFork,
      isCoinbase: Boolean
  ): TxValidationResult[Unit] = {
    for {
      _ <- checkVersion(tx)
      _ <- checkNetworkId(tx)
      _ <- checkNonCoinbaseInputs(tx, isCoinbase)
      _ <- checkInputNum(tx, chainIndex.isIntraGroup)
      _ <- checkOutputNum(tx, chainIndex.isIntraGroup)
      _ <- checkScriptSigNum(tx, chainIndex.isIntraGroup)
      _ <- checkGasBound(tx, isCoinbase, hardFork)
      _ <- checkOutputStats(tx, hardFork)
      _ <- checkChainIndex(tx, chainIndex)
      _ <- checkUniqueInputs(tx, checkDoubleSpending)
    } yield ()
  }
  protected[validation] def checkStateful(
      chainIndex: ChainIndex,
      tx: Transaction,
      worldState: WorldState.Cached,
      preOutputs: AVector[TxOutput],
      coinbaseNetReward: Option[U256],
      blockEnv: BlockEnv,
      txIndex: Int
  ): TxValidationResult[Unit] = {
    for {
      checked <- checkStatefulExceptTxScript(
        tx,
        blockEnv,
        preOutputs,
        coinbaseNetReward,
        txIndex
      )
      preAssetOutputs = getPrevAssetOutputs(preOutputs, tx)
      _ <- checkTxScript(
        chainIndex,
        tx,
        checked,
        worldState,
        preAssetOutputs,
        blockEnv,
        txIndex
      )
    } yield ()
  }
  protected[validation] def checkStatefulExceptTxScript(
      tx: Transaction,
      blockEnv: BlockEnv,
      preOutputs: AVector[TxOutput],
      coinbaseNetReward: Option[U256],
      txIndex: Int
  ): TxValidationResult[PreScriptValidation] = {
    for {
      _                <- checkLockTime(preOutputs, blockEnv.timeStamp)
      _                <- checkAlphBalance(tx, preOutputs, coinbaseNetReward)
      requiredIssuance <- checkTokenBalance(tx, preOutputs)
      gasRemaining <- checkGasAndWitnesses(
        tx,
        preOutputs,
        blockEnv,
        coinbaseNetReward.isDefined,
        txIndex
      )
    } yield PreScriptValidation(gasRemaining, requiredIssuance)
  }

  protected def getPrevAssetOutputs(
      prevOutputs: AVector[TxOutput],
      tx: Transaction
  ): AVector[AssetOutput] = {
    prevOutputs.take(tx.unsigned.inputs.length).asUnsafe[AssetOutput]
  }

  // format off for the sake of reading and checking rules
  // format: off
  protected[validation] def checkVersion(tx: Transaction): TxValidationResult[Unit]
  protected[validation] def checkNetworkId(tx: Transaction): TxValidationResult[Unit]
  protected[validation] def checkNonCoinbaseInputs(tx: Transaction, isCoinbase: Boolean): TxValidationResult[Unit]
  protected[validation] def checkInputNum(tx: Transaction, isIntraGroup: Boolean): TxValidationResult[Unit]
  protected[validation] def checkOutputNum(tx: Transaction, isIntraGroup: Boolean): TxValidationResult[Unit]
  protected[validation] def checkScriptSigNum(tx: Transaction, isIntraGroup: Boolean): TxValidationResult[Unit]
  protected[validation] def checkGasBound(tx: TransactionAbstract, isCoinbase: Boolean, hardFork: HardFork): TxValidationResult[Unit]
  protected[validation] def checkOutputStats(tx: Transaction, hardFork: HardFork): TxValidationResult[U256]
  protected[validation] def getChainIndex(tx: TransactionAbstract): TxValidationResult[ChainIndex]
  protected[validation] def checkChainIndex(tx: Transaction, expected: ChainIndex): TxValidationResult[Unit]
  protected[validation] def checkUniqueInputs(tx: Transaction, checkDoubleSpending: Boolean): TxValidationResult[Unit]

  protected[validation] def checkLockTime(preOutputs: AVector[TxOutput], headerTs: TimeStamp): TxValidationResult[Unit]
  protected[validation] def checkAlphBalance(tx: Transaction, preOutputs: AVector[TxOutput], coinbaseNetReward: Option[U256]): TxValidationResult[Unit]
  protected[validation] def checkTokenBalance(tx: Transaction, preOutputs: AVector[TxOutput]): TxValidationResult[Map[TokenId, U256]]
  protected[validation] def checkTokenIssuance(
    tx: Transaction,
    requiredIssuance: Map[TokenId, U256],
    tokenIssuances: AVector[(TokenId, U256)],
    worldState: WorldState.Cached,
    blockEnv: BlockEnv
  ): TxValidationResult[Unit]
  def checkGasAndWitnesses(
    tx: Transaction,
    preOutputs: AVector[TxOutput],
    blockEnv: BlockEnv,
    isCoinbase: Boolean,
    txIndex: Int
  ): TxValidationResult[GasBox]
  protected[validation] def checkTxScript(
      chainIndex: ChainIndex,
      tx: Transaction,
      checked: PreScriptValidation,
      worldState: WorldState.Cached,
      preOutputs: AVector[AssetOutput],
      blockEnv: BlockEnv,
      txIndex: Int
    ): TxValidationResult[GasBox]
  // format: on
}

// Note: only non-coinbase transactions are validated here
object TxValidation {
  import ValidationStatus._

  // On the mainnet and the testnet, the token issuance check applies to blocks from this time.
  // Older blocks keep the old rule, so a full sync still accepts them.
  // scalastyle:off magic.number
  val NewTokenCheckTimeStamp: TimeStamp = TimeStamp.unsafe(1796890440000L) // 2026-12-10T08:14:00Z
  // scalastyle:on magic.number

  def isNewTokenCheckEnabled(blockEnv: BlockEnv): Boolean = {
    import org.alephium.protocol.model.NetworkId.{AlephiumMainNet, AlephiumTestNet}
    val networkId    = blockEnv.networkId
    val hasOldBlocks = networkId == AlephiumMainNet || networkId == AlephiumTestNet
    blockEnv.getHardFork().isDanubeEnabled() &&
    (!hasOldBlocks || blockEnv.timeStamp >= NewTokenCheckTimeStamp)
  }

  final private[validation] case class PreScriptValidation(
      gasRemaining: GasBox,
      requiredIssuance: Map[TokenId, U256]
  )

  final private[flow] case class MempoolTxValidationContext(
      txId: TransactionId,
      chainIndex: ChainIndex,
      groupView: BlockFlowGroupView[WorldState.Cached],
      blockEnv: BlockEnv,
      preOutputs: AVector[AssetOutput],
      statelessTx: Transaction
  ) {
    val metadata: MempoolTxMetadata =
      MempoolTxMetadata(
        Some(preOutputs.head.lockupScript),
        getMaximalGasPerBlock(blockEnv.getHardFork())
      )
  }

  def build(implicit
      groupConfig: GroupConfig,
      networkConfig: NetworkConfig,
      logConfig: LogConfig
  ): TxValidation =
    new Impl()

  // scalastyle:off number.of.methods
  class Impl(implicit
      val groupConfig: GroupConfig,
      val networkConfig: NetworkConfig,
      val logConfig: LogConfig
  ) extends TxValidation {
    protected[validation] def checkVersion(tx: Transaction): TxValidationResult[Unit] = {
      if (tx.unsigned.version == DefaultTxVersion) {
        validTx(())
      } else {
        invalidTx(InvalidTxVersion)
      }
    }

    protected[validation] def checkNetworkId(tx: Transaction): TxValidationResult[Unit] = {
      if (tx.unsigned.networkId == networkConfig.networkId) {
        validTx(())
      } else {
        invalidTx(InvalidNetworkId)
      }
    }

    protected[validation] def checkNonCoinbaseInputs(
        tx: Transaction,
        isCoinbase: Boolean
    ): TxValidationResult[Unit] = {
      if (!isCoinbase && tx.unsigned.inputs.isEmpty) invalidTx(NoInputs) else validTx(())
    }

    protected[validation] def checkInputNum(
        tx: Transaction,
        isIntraGroup: Boolean
    ): TxValidationResult[Unit] = {
      if (isIntraGroup) checkIntraGroupInputNum(tx) else checkInterGroupInputNum(tx)
    }
    protected[validation] def checkIntraGroupInputNum(tx: Transaction): TxValidationResult[Unit] = {
      checkInputNumCommon(tx.inputsLength)
    }
    protected[validation] def checkInterGroupInputNum(tx: Transaction): TxValidationResult[Unit] = {
      if (tx.contractInputs.nonEmpty) {
        invalidTx(ContractInputForInterGroupTx)
      } else {
        checkInputNumCommon(tx.unsigned.inputs.length)
      }
    }
    protected[validation] def checkInputNumCommon(inputNum: Int): TxValidationResult[Unit] = {
      // inputNum can be 0 due to coinbase tx
      if (inputNum > ALPH.MaxTxInputNum) {
        invalidTx(TooManyInputs)
      } else {
        validTx(())
      }
    }

    protected[validation] def checkOutputNum(
        tx: Transaction,
        isIntraGroup: Boolean
    ): TxValidationResult[Unit] = {
      if (isIntraGroup) checkIntraGroupOutputNum(tx) else checkInterGroupOutputNum(tx)
    }
    @inline protected[validation] def checkIntraGroupOutputNum(
        tx: Transaction
    ): TxValidationResult[Unit] = {
      checkOutputNumCommon(tx.outputsLength)
    }
    @inline protected[validation] def checkInterGroupOutputNum(
        tx: Transaction
    ): TxValidationResult[Unit] = {
      if (tx.generatedOutputs.nonEmpty) {
        invalidTx(GeneratedOutputForInterGroupTx)
      } else {
        checkOutputNumCommon(tx.unsigned.fixedOutputs.length)
      }
    }
    @inline protected[validation] def checkOutputNumCommon(
        outputNum: Int
    ): TxValidationResult[Unit] = {
      if (outputNum == 0) {
        invalidTx(NoOutputs)
      } else if (outputNum > ALPH.MaxTxOutputNum) {
        invalidTx(TooManyOutputs)
      } else {
        validTx(())
      }
    }

    protected[validation] def checkScriptSigNum(
        tx: Transaction,
        isIntraGroup: Boolean
    ): TxValidationResult[Unit] = {
      if (isIntraGroup) checkIntraGroupScriptSigNum(tx) else checkInterGroupScriptSigNum(tx)
    }
    @inline protected[validation] def checkIntraGroupScriptSigNum(
        tx: Transaction
    ): TxValidationResult[Unit] = {
      if (tx.scriptSignatures.length > ALPH.MaxScriptSigNum) {
        invalidTx(TooManyScriptSignatures)
      } else {
        validTx(())
      }
    }
    @inline protected[validation] def checkInterGroupScriptSigNum(
        tx: Transaction
    ): TxValidationResult[Unit] = {
      if (tx.scriptSignatures.length != 0) {
        invalidTx(UnexpectedScriptSignatures)
      } else {
        validTx(())
      }
    }

    protected[validation] def checkGasBound(
        tx: TransactionAbstract,
        isCoinbase: Boolean,
        hardFork: HardFork
    ): TxValidationResult[Unit] = {
      if (!GasBox.validate(tx.unsigned.gasAmount, hardFork)) {
        invalidTx(InvalidStartGas)
      } else if (!GasPrice.validate(tx.unsigned.gasPrice, isCoinbase, hardFork)) {
        invalidTx(InvalidGasPrice)
      } else {
        validTx(())
      }
    }

    protected[validation] def checkOutputStats(
        tx: Transaction,
        hardFork: HardFork
    ): TxValidationResult[U256] = {
      for {
        _      <- checkEachOutputStats(tx, hardFork)
        amount <- checkAlphOutputAmount(tx)
      } yield amount
    }

    protected[validation] def checkEachOutputStats(
        tx: Transaction,
        hardFork: HardFork
    ): TxValidationResult[Unit] = {
      for {
        _ <- tx.unsigned.fixedOutputs.foreachE(checkEachOutputStat(_, hardFork))
        _ <- tx.generatedOutputs.foreachE(checkEachOutputStat(_, hardFork))
      } yield ()
    }

    protected[validation] def checkEachOutputStat(
        output: TxOutput,
        hardFork: HardFork
    ): TxValidationResult[Unit] = {
      for {
        _ <- checkOutputAmount(output, hardFork)
        _ <- checkP2MPKStat(output, hardFork)
        _ <- checkP2PKStat(output, hardFork)
        _ <- checkP2HMPKStat(output, hardFork)
        _ <- checkOutputDataState(output)
      } yield ()
    }

    @inline private def checkOutputAmount(
        output: TxOutput,
        hardFork: HardFork
    ): TxValidationResult[Unit] = {
      if (hardFork.isLemanEnabled()) {
        checkOutputAmountLeman(output)
      } else {
        checkOutputAmountGenesis(output)
      }
    }

    @inline private def checkOutputAmountLeman(
        output: TxOutput
    ): TxValidationResult[Unit] = {
      val numTokenBound =
        if (output.isAsset) maxTokenPerAssetUtxo else maxTokenPerContractUtxo
      val validated = output.amount >= dustUtxoAmount &&
        output.tokens.length <= numTokenBound &&
        output.tokens.forall(_._2.nonZero) &&
        // If the asset output contains token, it has to contains exact dust amount of ALPH
        (output.isContract || output.tokens.isEmpty || output.amount == dustUtxoAmount)
      if (validated) Right(()) else invalidTx(InvalidOutputStats)
    }

    @inline private def checkOutputAmountGenesis(
        output: TxOutput
    ): TxValidationResult[Unit] = {
      val validated = output.amount >= deprecatedDustUtxoAmount &&
        output.tokens.length <= deprecatedMaxTokenPerUtxo &&
        output.tokens.forall(_._2.nonZero)
      if (validated) Right(()) else invalidTx(InvalidOutputStats)
    }

    @inline private def checkP2PKStat(
        output: TxOutput,
        hardFork: HardFork
    ): TxValidationResult[Unit] = {
      if (hardFork.isDanubeEnabled()) {
        Right(())
      } else {
        output.lockupScript match {
          case _: LockupScript.P2PK => invalidTx(InvalidLockupScriptPreDanube)
          case _                    => Right(())
        }
      }
    }

    @inline private def checkP2HMPKStat(
        output: TxOutput,
        hardFork: HardFork
    ): TxValidationResult[Unit] = {
      if (hardFork.isDanubeEnabled()) {
        Right(())
      } else {
        output.lockupScript match {
          case _: LockupScript.P2HMPK => invalidTx(InvalidLockupScriptPreDanube)
          case _                      => Right(())
        }
      }
    }

    @inline private def checkP2MPKStat(
        output: TxOutput,
        hardFork: HardFork
    ): TxValidationResult[Unit] = {
      if (hardFork.isLemanEnabled()) {
        output.lockupScript match {
          case LockupScript.P2MPKH(pkHashes, _) =>
            if (pkHashes.length > ALPH.MaxKeysInP2MPK) {
              invalidTx(TooManyKeysInMultisig)
            } else {
              Right(())
            }
          case _ => Right(())
        }
      } else {
        Right(())
      }
    }

    @inline private def checkOutputDataState(
        output: TxOutput
    ): TxValidationResult[Unit] = {
      output match {
        case output: AssetOutput =>
          if (output.additionalData.length > ALPH.MaxOutputDataSize) {
            invalidTx(OutputDataSizeExceeded)
          } else {
            Right(())
          }
        case _ => Right(())
      }
    }

    protected[validation] def checkAlphOutputAmount(tx: Transaction): TxValidationResult[U256] = {
      tx.attoAlphAmountInOutputs match {
        case Some(total) => validTx(total)
        case None        => invalidTx(BalanceOverFlow)
      }
    }

    protected[validation] def checkChainIndex(
        tx: Transaction,
        expected: ChainIndex
    ): TxValidationResult[Unit] = {
      val ok1 = tx.unsigned.inputs.forall(_.fromGroup == expected.from)
      val ok2 = tx.unsigned.fixedOutputs.forall(output => expected.relateTo(output.toGroup))
      val ok3 = tx.generatedOutputs.forall {
        case output: AssetOutput => expected.relateTo(output.toGroup)
        case _                   => true
      }
      // when the transaction in for intra group, the fixedOutputs might be empty
      val ok4 = expected.isIntraGroup || tx.unsigned.fixedOutputs.exists(_.toGroup == expected.to)
      if (!ok1) {
        invalidTx(InvalidInputGroupIndex)
      } else if ((!ok2) || (!ok3) || (!ok4)) {
        invalidTx(InvalidOutputGroupIndex)
      } else {
        validTx(())
      }
    }

    @SuppressWarnings(Array("org.wartremover.warts.IterableOps"))
    protected[validation] def getChainIndex(
        tx: TransactionAbstract
    ): TxValidationResult[ChainIndex] = {
      val inputIndexes = tx.unsigned.inputs.map(_.fromGroup).toSet
      if (inputIndexes.size != 1) {
        invalidTx(InvalidInputGroupIndex)
      } else {
        val fromIndex = inputIndexes.head
        val outputIndexes =
          (0 until tx.outputsLength).view
            .map(index => getToGroup(tx.getOutput(index), fromIndex))
            .filter(_ != fromIndex)
            .toSet
        outputIndexes.size match {
          case 0 => validTx(ChainIndex(fromIndex, fromIndex))
          case 1 => validTx(ChainIndex(fromIndex, outputIndexes.head))
          case _ => invalidTx(InvalidOutputGroupIndex)
        }
      }
    }

    private def getToGroup(output: TxOutput, fromIndex: GroupIndex): GroupIndex =
      output match {
        case o: AssetOutput    => o.toGroup
        case _: ContractOutput => fromIndex
      }

    protected[validation] def checkUniqueInputs(
        tx: Transaction,
        checkDoubleSpending: Boolean
    ): TxValidationResult[Unit] = {
      if (checkDoubleSpending) {
        val utxoUsed = scala.collection.mutable.Set.empty[TxOutputRef]
        tx.unsigned.inputs.foreachE { input =>
          if (utxoUsed.contains(input.outputRef)) {
            invalidTx(TxDoubleSpending)
          } else {
            utxoUsed += input.outputRef
            validTx(())
          }
        }
      } else {
        validTx(())
      }
    }

    protected[validation] def checkLockTime(
        preOutputs: AVector[TxOutput],
        headerTs: TimeStamp
    ): TxValidationResult[Unit] = {
      if (preOutputs.forall(checkLockTime(_, headerTs))) {
        validTx(())
      } else {
        invalidTx(TimeLockedTx)
      }
    }

    @inline private def checkLockTime(output: TxOutput, headerTs: TimeStamp): Boolean =
      output match {
        case o: AssetOutput if o.lockTime > headerTs => false
        case _                                       => true
      }

    protected[validation] def checkAlphBalance(
        tx: Transaction,
        preOutputs: AVector[TxOutput],
        coinbaseNetReward: Option[U256]
    ): TxValidationResult[Unit] = {
      val inputSum = preOutputs.fold(coinbaseNetReward.getOrElse(U256.Zero))(_ addUnsafe _.amount)
      val result = for {
        outputSum <- tx.attoAlphAmountInOutputs
        allOutSum <- outputSum.add(tx.gasFeeUnsafe) // safe after gas bound check
      } yield allOutSum == inputSum
      result match {
        case Some(true)  => validTx(())
        case Some(false) => invalidTx(InvalidAlphBalance)
        case None        => invalidTx(BalanceOverFlow)
      }
    }

    protected[validation] def checkTokenBalance(
        tx: Transaction,
        preOutputs: AVector[TxOutput]
    ): TxValidationResult[Map[TokenId, U256]] = {
      for {
        inputBalances  <- computeTokenBalances(preOutputs)
        outputBalances <- computeTokenBalances(tx.allOutputs)
        required <- {
          val payable   = tx.isEntryMethodPayable && tx.scriptExecutionOk
          val newTokens = Map.newBuilder[TokenId, U256]
          val valid = outputBalances.forall { case (tokenId, amount) =>
            inputBalances.get(tokenId) match {
              case Some(input) => if (payable) amount <= input else amount == input
              case None if payable =>
                newTokens += tokenId -> amount
                true
              case None => false
            }
          }
          if (valid) validTx(newTokens.result()) else invalidTx(InvalidTokenBalance)
        }
      } yield required
    }

    protected[validation] def checkTokenIssuance(
        tx: Transaction,
        requiredIssuance: Map[TokenId, U256],
        tokenIssuances: AVector[(TokenId, U256)],
        worldState: WorldState.Cached,
        blockEnv: BlockEnv
    ): TxValidationResult[Unit] = {
      if (requiredIssuance.isEmpty || !TxValidation.isNewTokenCheckEnabled(blockEnv)) {
        validTx(())
      } else {
        // Deduct each successful issuance from the amount to account for. This permits burns
        // and avoids overflowing an intermediate sum when there are multiple receipts.
        val remaining = mutable.Map.from(requiredIssuance)
        tokenIssuances.foreach { case (tokenId, issued) =>
          remaining.get(tokenId).foreach { needed =>
            if (issued >= needed) {
              remaining -= tokenId
            } else {
              remaining.update(tokenId, needed.subUnsafe(issued))
            }
          }
        }
        if (remaining.nonEmpty) {
          invalidTx(InvalidTokenBalance)
        } else {
          checkNewTokenIssuers(tx, requiredIssuance.keySet, worldState)
        }
      }
    }

    // Read the issuers from the world state before committing this transaction.
    private def checkNewTokenIssuers(
        tx: Transaction,
        tokenIds: Set[TokenId],
        worldState: WorldState.Cached
    ): TxValidationResult[Unit] = {
      val contractTokens = tx.generatedOutputs.iterator.collect { case output: ContractOutput =>
        TokenId.from(output.lockupScript.contractId)
      }.toSet
      if (!tokenIds.subsetOf(contractTokens)) {
        invalidTx(InvalidTokenBalance)
      } else {
        EitherF.foreachTry(tokenIds) { tokenId =>
          val issuer = ContractId.unsafe(tokenId.value)
          from[InvalidTxStatus, Boolean](worldState.contractExists(issuer)).flatMap { exists =>
            if (exists) invalidTx(InvalidTokenBalance) else validTx(())
          }
        }
      }
    }

    @SuppressWarnings(Array("org.wartremover.warts.OptionPartial"))
    protected[validation] def computeTokenBalances(
        outputs: AVector[TxOutput]
    ): TxValidationResult[mutable.Map[TokenId, U256]] =
      try {
        val balances = mutable.Map.empty[TokenId, U256]
        outputs.foreach { output =>
          output.tokens.foreach { case (tokenId, amount) =>
            val total = balances.getOrElse(tokenId, U256.Zero)
            balances.put(tokenId, total.add(amount).get)
          }
        }
        Right(balances)
      } catch {
        case _: NoSuchElementException => Left(Right(BalanceOverFlow))
      }

    def checkGasAndWitnesses(
        tx: Transaction,
        preOutputs: AVector[TxOutput],
        blockEnv: BlockEnv,
        isCoinbase: Boolean,
        txIndex: Int
    ): TxValidationResult[GasBox] = {
      for {
        gasRemaining0 <- checkBasicGas(tx, tx.unsigned.gasAmount)
        gasRemaining1 <- checkWitnesses(
          tx,
          preOutputs,
          blockEnv,
          gasRemaining0,
          isCoinbase,
          txIndex
        )
      } yield gasRemaining1
    }

    protected[validation] def checkBasicGas(
        tx: Transaction,
        gasRemaining: GasBox
    ): TxValidationResult[GasBox] = {
      val inputGas      = GasSchedule.txInputBaseGas.mulUnsafe(tx.unsigned.inputs.length)
      val outputGas     = GasSchedule.txOutputBaseGas.mulUnsafe(tx.unsigned.fixedOutputs.length)
      val totalBasicGas = GasSchedule.txBaseGas.addUnsafe(inputGas).addUnsafe(outputGas)
      gasRemaining.sub(totalBasicGas).toRight(Right(OutOfGas))
    }

    @inline private[validation] def sameUnlockScriptAsPrevious(
        unlockScript: UnlockScript,
        previousUnlockScript: UnlockScript,
        hardFork: HardFork
    ): Boolean = {
      if (hardFork.isLemanEnabled()) {
        // Make `SameAsPrevious` optional to keep backward compatibility
        unlockScript == UnlockScript.SameAsPrevious || unlockScript == previousUnlockScript
      } else {
        unlockScript == previousUnlockScript
      }
    }

    protected[validation] def checkWitnesses(
        tx: Transaction,
        preOutputs: AVector[TxOutput],
        blockEnv: BlockEnv,
        gasRemaining: GasBox,
        isCoinbase: Boolean,
        txIndex: Int
    ): TxValidationResult[GasBox] = {
      assume(tx.unsigned.inputs.length <= preOutputs.length)
      val signatures = Stack.popOnly(tx.inputSignatures.reverse)
      val txEnv      = TxEnv(tx, getPrevAssetOutputs(preOutputs, tx), signatures, txIndex)
      val inputs     = tx.unsigned.inputs
      for {
        remaining <- EitherF.foldTry(inputs.indices, gasRemaining) { case (gasRemaining, idx) =>
          val unlockScript = inputs(idx).unlockScript
          if (
            idx > 0 &&
            preOutputs(idx).lockupScript == preOutputs(idx - 1).lockupScript &&
            sameUnlockScriptAsPrevious(
              unlockScript,
              inputs(idx - 1).unlockScript,
              blockEnv.getHardFork()
            )
          ) {
            validTx(gasRemaining)
          } else {
            checkLockupScript(
              blockEnv,
              txEnv,
              gasRemaining,
              preOutputs(idx).lockupScript,
              unlockScript,
              isCoinbase
            )
          }
        }
        _ <- if (signatures.isEmpty) validTx(()) else invalidTx(TooManyInputSignatures)
      } yield remaining
    }

    protected[validation] def checkLockupScript(
        blockEnv: BlockEnv,
        txEnv: TxEnv,
        gasRemaining: GasBox,
        lockupScript: LockupScript,
        unlockScript: UnlockScript,
        isCoinbase: Boolean
    ): TxValidationResult[GasBox] = {
      (lockupScript, unlockScript) match {
        case (lock: LockupScript.P2PKH, unlock: UnlockScript.P2PKH) =>
          checkP2pkh(txEnv, txEnv.txId.bytes, gasRemaining, lock, unlock.publicKey)
        case (lock: LockupScript.P2MPKH, unlock: UnlockScript.P2MPKH) =>
          checkP2mpkh(txEnv, gasRemaining, lock, unlock)
        case (lock: LockupScript.P2SH, unlock: UnlockScript.P2SH) =>
          checkP2SH(blockEnv, txEnv, gasRemaining, lock, unlock)
        case (lock: LockupScript.P2PKH, unlock: UnlockScript.PoLW) if isCoinbase =>
          assume(blockEnv.getHardFork() >= HardFork.Rhone)
          val addressTo = txEnv.fixedOutputs(0).lockupScript
          val preImage  = UnlockScript.PoLW.buildPreImage(lock, addressTo)
          checkP2pkh(txEnv, preImage, gasRemaining, lock, unlock.publicKey)
        case (lock: LockupScript.P2PK, UnlockScript.P2PK)
            if blockEnv.getHardFork().isDanubeEnabled() =>
          checkP2pk(txEnv, txEnv.txId.bytes, gasRemaining, lock)
        case (lock: LockupScript.P2HMPK, unlock: UnlockScript.P2HMPK)
            if blockEnv.getHardFork().isDanubeEnabled() =>
          checkP2hmpk(txEnv, txEnv.txId.bytes, gasRemaining, lock, unlock)
        case _ =>
          invalidTx(InvalidUnlockScriptType)
      }
    }

    private def checkSignature(
        txEnv: TxEnv,
        preImage: ByteString,
        gasRemaining: GasBox,
        publicKey: PublicKeyLike
    ): TxValidationResult[GasBox] = {
      publicKey match {
        case PublicKeyLike.SecP256K1(key) =>
          checkSecP256K1Signature(txEnv, preImage, gasRemaining, key)
        case PublicKeyLike.SecP256R1(key) =>
          checkSecP256R1Signature(txEnv, preImage, gasRemaining, key)
        case PublicKeyLike.ED25519(key) =>
          checkED25519Signature(txEnv, preImage, gasRemaining, key)
        case PublicKeyLike.WebAuthn(key) =>
          checkWebAuthnSignature(txEnv, preImage, gasRemaining, key)
      }
    }

    protected[validation] def checkP2pk(
        txEnv: TxEnv,
        preImage: ByteString,
        gasRemaining: GasBox,
        lock: LockupScript.P2PK
    ): TxValidationResult[GasBox] = {
      checkSignature(txEnv, preImage, gasRemaining, lock.publicKey)
    }

    protected[validation] def checkP2hmpk(
        txEnv: TxEnv,
        preImage: ByteString,
        gasRemaining: GasBox,
        lock: LockupScript.P2HMPK,
        unlock: UnlockScript.P2HMPK
    ): TxValidationResult[GasBox] = {
      if (lock.p2hmpkHash != unlock.calHash()) {
        invalidTx(InvalidP2hmpkHash)
      } else if (unlock.publicKeys.length > ALPH.MaxKeysInP2HMPK) {
        invalidTx(TooManyKeysInMultisig)
      } else {
        unlock.publicKeyIndexes.foldE(gasRemaining) { case (gasBox, index) =>
          checkSignature(txEnv, preImage, gasBox, unlock.publicKeys(index))
        }
      }
    }

    protected[validation] def checkSecP256R1Signature(
        txEnv: TxEnv,
        preImage: ByteString,
        gasRemaining: GasBox,
        publicKey: SecP256R1PublicKey
    ): TxValidationResult[GasBox] = {
      txEnv.signatures.pop() match {
        case Right(signature) =>
          if (!SecP256R1.verify(preImage, signature.toSecP256R1Signature, publicKey)) {
            invalidTx(InvalidSignature)
          } else {
            fromOption(gasRemaining.sub(GasSchedule.secp256R1UnlockGas), OutOfGas)
          }
        case Left(_) => invalidTx(NotEnoughSignature)
      }
    }

    protected[validation] def checkED25519Signature(
        txEnv: TxEnv,
        preImage: ByteString,
        gasRemaining: GasBox,
        publicKey: ED25519PublicKey
    ): TxValidationResult[GasBox] = {
      txEnv.signatures.pop() match {
        case Right(signature) =>
          if (!ED25519.verify(preImage, signature.toED25519Signature, publicKey)) {
            invalidTx(InvalidSignature)
          } else {
            fromOption(gasRemaining.sub(GasSchedule.ed25519UnlockGas), OutOfGas)
          }
        case Left(_) => invalidTx(NotEnoughSignature)
      }
    }

    protected[validation] def checkWebAuthnSignature(
        txEnv: TxEnv,
        preImage: ByteString,
        gasRemaining: GasBox,
        publicKey: SecP256R1PublicKey
    ): TxValidationResult[GasBox] = {
      WebAuthn.tryDecode(() => txEnv.signatures.pop().toOption) match {
        case Right(webauthn) =>
          txEnv.signatures.pop() match {
            case Right(signature) =>
              if (!webauthn.verify(preImage, signature.toSecP256R1Signature, publicKey)) {
                invalidTx(InvalidSignature)
              } else {
                fromOption(
                  gasRemaining.sub(GasSchedule.webauthnUnlockGas(webauthn.bytesLength)),
                  OutOfGas
                )
              }
            case Left(_) => invalidTx(NotEnoughSignature)
          }
        case Left(error) => invalidTx(InvalidWebauthnPayload(error))
      }
    }

    protected[validation] def checkP2pkh(
        txEnv: TxEnv,
        preImage: ByteString,
        gasRemaining: GasBox,
        lock: LockupScript.P2PKH,
        publicKey: PublicKey
    ): TxValidationResult[GasBox] = {
      if (Hash.hash(publicKey.bytes) != lock.pkHash) {
        invalidTx(InvalidPublicKeyHash)
      } else {
        checkSecP256K1Signature(txEnv, preImage, gasRemaining, publicKey)
      }
    }

    private def checkSecP256K1Signature(
        txEnv: TxEnv,
        preImage: ByteString,
        gasRemaining: GasBox,
        publicKey: PublicKey
    ): TxValidationResult[GasBox] = {
      txEnv.signatures.pop() match {
        case Right(signature) =>
          if (!SignatureSchema.verify(preImage, signature.toSecP256K1Signature, publicKey)) {
            invalidTx(InvalidSignature)
          } else {
            fromOption(gasRemaining.sub(GasSchedule.secp256K1UnlockGas), OutOfGas)
          }
        case Left(_) => invalidTx(NotEnoughSignature)
      }
    }

    protected[validation] def checkP2mpkh(
        txEnv: TxEnv,
        gasRemaining: GasBox,
        lock: LockupScript.P2MPKH,
        unlock: UnlockScript.P2MPKH
    ): TxValidationResult[GasBox] = {
      if (unlock.indexedPublicKeys.length != lock.m) {
        invalidTx(InvalidNumberOfPublicKey)
      } else if (!UnlockScript.validateP2mpkh(unlock)) {
        invalidTx(InvalidP2mpkhUnlockScript)
      } else {
        unlock.indexedPublicKeys
          .foldE(gasRemaining) { case (gasBox, (publicKey, index)) =>
            lock.pkHashes.get(index) match {
              case Some(pkHash) =>
                if (Hash.hash(publicKey.bytes) != pkHash) {
                  invalidTx(InvalidPublicKeyHash)
                } else {
                  checkSecP256K1Signature(txEnv, txEnv.txId.bytes, gasBox, publicKey)
                }
              case None =>
                invalidTx(InvalidP2mpkhUnlockScript)
            }
          }
      }
    }

    @inline protected[validation] def checkP2SH(
        blockEnv: BlockEnv,
        txEnv: TxEnv,
        gasRemaining: GasBox,
        lock: LockupScript.P2SH,
        unlock: UnlockScript.P2SH
    ): TxValidationResult[GasBox] = {
      checkUnlockScript(
        blockEnv,
        txEnv,
        gasRemaining,
        lock.scriptHash,
        unlock.script,
        unlock.params
      )
    }

    protected[validation] def checkUnlockScript(
        blockEnv: BlockEnv,
        txEnv: TxEnv,
        gasRemaining: GasBox,
        expectedScriptHash: Hash,
        script: StatelessScript,
        params: AVector[Val]
    ): TxValidationResult[GasBox] = {
      if (script.hash != expectedScriptHash) {
        invalidTx(InvalidScriptHash)
      } else {
        fromExeResult(
          for {
            remaining0 <- VM.checkCodeSize(gasRemaining, script.bytes, blockEnv.getHardFork())
            remaining1 <- remaining0.use(GasHash.gas(script.bytes.length))
            exeResult  <- StatelessVM.runAssetScript(blockEnv, txEnv, remaining1, script, params)
          } yield exeResult.gasRemaining,
          UnlockScriptExeFailed.apply
        )
      }
    }

    // scalastyle:off method.length
    protected[validation] def checkTxScript(
        chainIndex: ChainIndex,
        tx: Transaction,
        checked: PreScriptValidation,
        worldState: WorldState.Cached,
        preAssetOutputs: AVector[AssetOutput],
        blockEnv: BlockEnv,
        txIndex: Int
    ): TxValidationResult[GasBox] = {
      if (chainIndex.isIntraGroup) {
        tx.unsigned.scriptOpt match {
          case Some(script) =>
            val stagingWorldState = worldState.staging()
            executeTxScript(
              tx,
              script,
              checked.gasRemaining,
              stagingWorldState,
              preAssetOutputs,
              blockEnv,
              txIndex
            ) match {
              case Right(result) =>
                if (result.contractInputs != tx.contractInputs) {
                  invalidTx(InvalidContractInputs)
                } else {
                  for {
                    _ <- checkTokenIssuance(
                      tx,
                      checked.requiredIssuance,
                      result.tokenIssuances,
                      worldState,
                      blockEnv
                    )
                    _ <-
                      if (result.generatedOutputs == tx.generatedOutputs) {
                        validTx(())
                      } else {
                        invalidTx(InvalidGeneratedOutputs)
                      }
                    remaining <- checkScriptExeFlag(tx, true, result.gasBox)
                  } yield {
                    stagingWorldState.commit()
                    remaining
                  }
                }
              case Left(Right(error)) =>
                checkFailedTxScript(error, tx, script, preAssetOutputs, blockEnv.getHardFork())
              case Left(Left(ioFalure)) => Left(Left(ioFalure.error))
            }
          case None =>
            if (tx.contractInputs.nonEmpty) {
              invalidTx(InvalidContractInputs)
            } else if (tx.generatedOutputs.nonEmpty) {
              invalidTx(InvalidGeneratedOutputs)
            } else {
              checkScriptExeFlag(tx, true, checked.gasRemaining)
            }
        }
      } else {
        if (tx.unsigned.scriptOpt.nonEmpty) {
          invalidTx(UnexpectedTxScript)
        } else {
          checkScriptExeFlag(tx, true, checked.gasRemaining)
        }
      }
    }

    private def checkFailedTxScript(
        error: ExeFailure,
        tx: Transaction,
        script: StatefulScript,
        preAssetOutputs: AVector[AssetOutput],
        hardFork: HardFork
    ): TxValidationResult[GasBox] = error match {
      case _: ContractExecutionBlocked =>
        // A blocked call also invalidates a transaction marked as failed.
        invalidTx(BlockedContractCall)
      case _: BreakingInstr =>
        // This case should already be filtered by mempool and block assembly, double check here
        invalidTx(UsingBreakingInstrs)
      case _ if tx.contractInputs.nonEmpty =>
        // The failed script does not consume the declared contract inputs.
        invalidTx(ContractInputsShouldBeEmptyForFailedTxScripts)
      case _ =>
        for {
          gasBox <- checkScriptExeFlag(tx, false, GasBox.zero)
          _      <- checkFailedTxOutputs(tx, script, preAssetOutputs, hardFork)
        } yield gasBox
    }

    private def checkFailedTxOutputs(
        tx: Transaction,
        script: StatefulScript,
        preAssetOutputs: AVector[AssetOutput],
        hardFork: HardFork
    ): TxValidationResult[Unit] = {
      if (hardFork.isDanubeEnabled()) {
        FlowUtils.convertFailedScriptTx(preAssetOutputs, tx.toTemplate, script) match {
          case Some(failedTx) if failedTx.generatedOutputs == tx.generatedOutputs => validTx(())
          case Some(_) => invalidTx(InvalidGeneratedOutputs)
          case None    => invalidTx(InvalidRemainingBalancesForFailedScriptTx)
        }
      } else {
        validTx(())
      }
    }

    private def checkScriptExeFlag[T](
        tx: Transaction,
        expectedScriptExeOk: Boolean,
        result: T
    ): TxValidationResult[T] = {
      if (tx.scriptExecutionOk == expectedScriptExeOk) {
        validTx(result)
      } else {
        invalidTx(InvalidScriptExecutionFlag)
      }
    }

    private def executeTxScript(
        tx: TransactionAbstract,
        script: StatefulScript,
        gasRemaining: GasBox,
        worldState: WorldState.Staging,
        preAssetOutputs: AVector[AssetOutput],
        blockEnv: BlockEnv,
        txIndex: Int
    ): ExeResult[StatefulVM.TxScriptExecution] = {
      for {
        remaining <- VM.checkCodeSize(gasRemaining, script.bytes, blockEnv.getHardFork())
        result <-
          StatefulVM.runTxScript(
            worldState,
            blockEnv,
            tx,
            preAssetOutputs,
            script,
            remaining,
            txIndex
          )
      } yield result
    }
  }
  // scalastyle:on number.of.methods
}
