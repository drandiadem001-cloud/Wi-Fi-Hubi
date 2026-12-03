package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.model.DrandiControlState
import com.example.domain.model.DrandiDenialReason
import com.example.ui.components.IosGroupedCard
import com.example.ui.components.IosPrimaryButton
import com.example.ui.theme.IosColors

@Composable
fun ControlGateScreen(
  controlState: DrandiControlState,
  onRetrySync: () -> Unit,
  onSubmitActivationKey: (String) -> Unit,
  onOpenUpdateUrl: (String) -> Unit,
) {
  BackHandler(enabled = true) {
    // Fail-closed gate: back press never bypasses Drandi-TN Control Center denial.
  }

  var activationKeyInput by rememberSaveable { mutableStateOf("") }

  Box(
    modifier =
      Modifier.fillMaxSize()
        .background(IosColors.Background)
        .statusBarsPadding()
        .navigationBarsPadding()
        .imePadding()
        .padding(horizontal = 24.dp),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().widthIn(max = 480.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
      val badgeTint =
        when (controlState.reason) {
          DrandiDenialReason.CHECKING,
          DrandiDenialReason.ALLOWED,
          DrandiDenialReason.INVALID_KEY,
          DrandiDenialReason.UPDATE_REQUIRED -> IosColors.Blue
          DrandiDenialReason.BLOCKED,
          DrandiDenialReason.DISABLED,
          DrandiDenialReason.INTEGRITY_REQUIRED,
          DrandiDenialReason.NETWORK_ERROR -> IosColors.Destructive
        }

      IosShieldGateEmblem(tint = badgeTint)

      IosGroupedCard {
        Column(
          modifier = Modifier.fillMaxWidth().padding(20.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          val title =
            when (controlState.reason) {
              DrandiDenialReason.CHECKING -> stringResource(R.string.gate_checking_title)
              DrandiDenialReason.DISABLED -> stringResource(R.string.gate_disabled_title)
              DrandiDenialReason.BLOCKED -> stringResource(R.string.gate_blocked_title)
              DrandiDenialReason.INVALID_KEY -> stringResource(R.string.gate_key_title)
              DrandiDenialReason.INTEGRITY_REQUIRED -> stringResource(R.string.gate_integrity_title)
              DrandiDenialReason.UPDATE_REQUIRED ->
                controlState.updateInfo?.title?.takeIf { it.isNotBlank() }
                  ?: stringResource(R.string.gate_update_title)
              DrandiDenialReason.NETWORK_ERROR -> stringResource(R.string.gate_network_title)
              DrandiDenialReason.ALLOWED -> ""
            }

          val body =
            when (controlState.reason) {
              DrandiDenialReason.CHECKING -> stringResource(R.string.gate_checking_body)
              DrandiDenialReason.DISABLED -> stringResource(R.string.gate_disabled_body)
              DrandiDenialReason.BLOCKED -> stringResource(R.string.gate_blocked_body)
              DrandiDenialReason.INVALID_KEY -> stringResource(R.string.gate_key_subtitle)
              DrandiDenialReason.INTEGRITY_REQUIRED -> stringResource(R.string.gate_integrity_body)
              DrandiDenialReason.UPDATE_REQUIRED ->
                controlState.updateInfo?.description?.takeIf { it.isNotBlank() }
                  ?: stringResource(R.string.gate_update_default)
              DrandiDenialReason.NETWORK_ERROR -> stringResource(R.string.gate_network_body)
              DrandiDenialReason.ALLOWED -> ""
            }

          Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            color = IosColors.TextPrimary,
            textAlign = TextAlign.Center,
          )

          Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = IosColors.TextSecondary,
            textAlign = TextAlign.Center,
          )

          if (controlState.reason == DrandiDenialReason.CHECKING) {
            Spacer(modifier = Modifier.height(6.dp))
            CircularProgressIndicator(
              modifier = Modifier.size(26.dp),
              color = IosColors.Blue,
              strokeWidth = 2.6.dp,
            )
          } else if (controlState.reason == DrandiDenialReason.INVALID_KEY) {
            Spacer(modifier = Modifier.height(4.dp))
            Box(
              modifier =
                Modifier.fillMaxWidth()
                  .height(48.dp)
                  .clip(RoundedCornerShape(12.dp))
                  .background(IosColors.Background)
                  .border(
                    width = 0.8.dp,
                    color =
                      if (controlState.keyErrorMessage != null) IosColors.Destructive
                      else IosColors.Divider,
                    shape = RoundedCornerShape(12.dp),
                  )
                  .padding(horizontal = 14.dp),
              contentAlignment = Alignment.CenterStart,
            ) {
              if (activationKeyInput.isEmpty()) {
                Text(
                  text = stringResource(R.string.gate_key_placeholder),
                  style = MaterialTheme.typography.bodyLarge,
                  color = IosColors.TextSecondary,
                )
              }
              BasicTextField(
                value = activationKeyInput,
                onValueChange = { activationKeyInput = it },
                enabled = !controlState.isKeySubmitting,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = IosColors.TextPrimary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                cursorBrush = SolidColor(IosColors.Blue),
                modifier = Modifier.fillMaxWidth().testTag("gate_access_key_input"),
              )
            }

            if (controlState.keyErrorMessage != null) {
              Text(
                text =
                  controlState.keyErrorMessage.ifBlank { stringResource(R.string.gate_key_invalid) },
                style = MaterialTheme.typography.bodySmall,
                color = IosColors.Destructive,
                textAlign = TextAlign.Center,
              )
            }

            IosPrimaryButton(
              text = stringResource(R.string.gate_key_action),
              enabled = activationKeyInput.trim().isNotEmpty() && !controlState.isKeySubmitting,
              isLoading = controlState.isKeySubmitting,
              onClick = { onSubmitActivationKey(activationKeyInput.trim()) },
              testTag = "gate_verify_key_button",
            )
          } else {
            val updateUrl = controlState.updateInfo?.url
            if (controlState.reason == DrandiDenialReason.UPDATE_REQUIRED && !updateUrl.isNullOrBlank()) {
              Spacer(modifier = Modifier.height(4.dp))
              IosPrimaryButton(
                text = stringResource(R.string.gate_update_action),
                onClick = { onOpenUpdateUrl(updateUrl) },
                testTag = "gate_update_button",
              )
            }

            Spacer(modifier = Modifier.height(4.dp))
            IosPrimaryButton(
              text = stringResource(R.string.gate_retry_action),
              enabled = !controlState.isSyncing,
              isLoading = controlState.isSyncing,
              onClick = onRetrySync,
              testTag = "gate_retry_button",
            )
          }
        }
      }
    }
  }
}

@Composable
private fun IosShieldGateEmblem(tint: Color) {
  Canvas(modifier = Modifier.size(72.dp)) {
    val w = size.width
    val h = size.height
    drawCircle(
      color = tint.copy(alpha = 0.12f),
      radius = w * 0.5f,
      center = Offset(w / 2f, h / 2f),
    )
    val shield =
      Path().apply {
        moveTo(w * 0.50f, h * 0.22f)
        lineTo(w * 0.74f, h * 0.31f)
        lineTo(w * 0.72f, h * 0.55f)
        cubicTo(w * 0.70f, h * 0.69f, w * 0.58f, h * 0.77f, w * 0.50f, h * 0.81f)
        cubicTo(w * 0.42f, h * 0.77f, w * 0.30f, h * 0.69f, w * 0.28f, h * 0.55f)
        lineTo(w * 0.26f, h * 0.31f)
        close()
      }
    drawPath(
      path = shield,
      color = tint,
      style = Stroke(width = w * 0.06f, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
    drawCircle(color = tint, radius = w * 0.055f, center = Offset(w * 0.5f, h * 0.52f))
  }
}
