// «Свои»: встроенные уведомления без Google и ntfy.
// Пока работает фоновая служба (см. start_push_foreground_service.dart),
// приложение держит синхронизацию с сервером и само показывает уведомления.

import 'dart:async';

import 'package:audio_session/audio_session.dart';
import 'package:fluffychat/config/app_config.dart';
import 'package:fluffychat/l10n/l10n.dart';
import 'package:fluffychat/utils/matrix_sdk_extensions/matrix_locals.dart';
import 'package:fluffychat/utils/matrix_live_kit_calls/matrix_live_kit_call.dart';
import 'package:fluffychat/utils/notifications/push_helper.dart';
import 'package:fluffychat/widgets/fluffy_chat_app.dart';
import 'package:fluffychat/widgets/incoming_call_dialog.dart';
import 'package:flutter/widgets.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter_local_notifications/flutter_local_notifications.dart';
import 'package:just_audio/just_audio.dart';
import 'package:matrix/matrix.dart';

Future<void> requestAndroidNotificationPermission() async {
  try {
    await FlutterLocalNotificationsPlugin()
        .resolvePlatformSpecificImplementation<
          AndroidFlutterLocalNotificationsPlugin
        >()
        ?.requestNotificationsPermission();
  } catch (e, s) {
    Logs().w('[SvoiNotify] Unable to request notification permission', e, s);
  }
}

AudioPlayer? _ringPlayer;

Future<void> _stopRing() async {
  final player = _ringPlayer;
  _ringPlayer = null;
  try {
    await player?.stop();
    await player?.dispose();
  } catch (_) {}
}

/// Рингтон входящего звонка, когда приложение свёрнуто (служба работает).
Future<void> _ringInBackground(Event event) async {
  await _stopRing();
  final player = _ringPlayer = AudioPlayer();
  try {
    await player.setAndroidAudioAttributes(
      AndroidAudioAttributes(
        contentType: AndroidAudioContentType.sonification,
        usage: AndroidAudioUsage.notificationRingtone,
      ),
    );
    await player.setAsset('assets/sounds/call_ring.mp3');
    await player.setLoopMode(LoopMode.one);
    unawaited(player.play());
    final lifetime =
        event.tryParseRtcNotificationContent()?.lifetime ??
        RtcNotificationContent.defaultLifetime;
    final sub = event.room.client.onSync.stream.listen((_) {
      if (!event.room.hasActiveMatrixRtcCall && _ringPlayer == player) {
        _stopRing();
      }
    });
    Future.delayed(lifetime).then((_) {
      sub.cancel();
      if (_ringPlayer == player) _stopRing();
    });
  } catch (e, s) {
    Logs().w('[SvoiNotify] Unable to play ringtone', e, s);
    await _stopRing();
  }
}

Future<void> showAndroidSyncNotification(
  Event event, {
  required BuildContext context,
  required String? activeRoomId,
}) async {
  try {
    final client = event.room.client;
    if (event.senderId == client.userID) return;

    final room = event.room;
    final resumed =
        WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed;
    if (resumed && activeRoomId == room.id) return;

    final l10n = L10n.of(context);
    final matrixLocals = MatrixLocals(l10n);

    final isCall =
        event.type == RtcNotificationContent.eventType &&
        event.tryParseRtcNotificationContent()?.notificationType == .ring;

    String body;
    if (isCall) {
      body = 'Входящий звонок';
      if (resumed) {
        final dialogContext =
            FluffyChatApp.router.routerDelegate.navigatorKey.currentContext ??
            context;
        showDialog<bool>(
          context: dialogContext,
          builder: (_) => IncomingCallDialog(event: event),
        ).then((join) {
          if (join != true) return;
          if (!dialogContext.mounted) return;
          FluffyChatApp.router.go('/rooms/${room.id}?action=call');
        });
      } else {
        _ringInBackground(event);
      }
    } else {
      body = event.calcLocalizedBody(
        matrixLocals,
        plaintextBody: true,
        hideReply: true,
        hideEdit: true,
        removeMarkdown: true,
      );
      if (!room.isDirectChat) {
        final sender = event.senderFromMemoryOrFallback.calcDisplayname();
        body = '$sender: $body';
      }
    }

    // Тот же id, что и у обычных push-уведомлений: не будет дублей по комнате
    final id = '${client.clientName}_${room.id}'.hashCode;

    await FlutterLocalNotificationsPlugin().show(
      id: id,
      title: room.getLocalizedDisplayname(matrixLocals),
      body: body,
      notificationDetails: NotificationDetails(
        android: AndroidNotificationDetails(
          AppConfig.pushNotificationsChannelId,
          l10n.incomingMessages,
          importance: Importance.high,
          priority: Priority.max,
          category: isCall
              ? AndroidNotificationCategory.call
              : AndroidNotificationCategory.message,
          groupKey: client.clientName,
        ),
      ),
      payload: FluffyChatPushPayload(
        client.clientName,
        room.id,
        event.eventId,
      ).toString(),
    );
  } catch (e, s) {
    Logs().w('[SvoiNotify] Unable to show notification', e, s);
  }
}
