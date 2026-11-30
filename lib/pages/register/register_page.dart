// SPDX-License-Identifier: AGPL-3.0-or-later

import 'dart:convert';

import 'package:fluffychat/utils/platform_infos.dart';
import 'package:fluffychat/widgets/layouts/login_scaffold.dart';
import 'package:fluffychat/widgets/matrix.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';
import 'package:matrix/matrix.dart';

/// Регистрация нового аккаунта по коду приглашения (m.login.registration_token).
class RegisterPage extends StatefulWidget {
  final Client client;
  const RegisterPage({required this.client, super.key});

  @override
  State<RegisterPage> createState() => _RegisterPageState();
}

class _RegisterPageState extends State<RegisterPage> {
  final usernameController = TextEditingController();
  final passwordController = TextEditingController();
  final password2Controller = TextEditingController();
  final codeController = TextEditingController();
  final displayNameController = TextEditingController();

  String? usernameError;
  String? passwordError;
  String? codeError;
  String? generalError;
  bool loading = false;
  bool showPassword = false;

  @override
  void dispose() {
    usernameController.dispose();
    passwordController.dispose();
    password2Controller.dispose();
    codeController.dispose();
    displayNameController.dispose();
    super.dispose();
  }

  String _normalizeUsername(String input) {
    var name = input.trim().toLowerCase();
    if (name.startsWith('@')) name = name.substring(1);
    final colon = name.indexOf(':');
    if (colon != -1) name = name.substring(0, colon);
    return name;
  }

  bool _validate() {
    final username = _normalizeUsername(usernameController.text);
    String? uErr;
    String? pErr;
    String? cErr;

    if (username.isEmpty) {
      uErr = 'Придумай логин';
    } else if (!RegExp(r'^[a-z0-9._=\-/]+$').hasMatch(username)) {
      uErr = 'Только латиница, цифры и . _ -';
    }

    if (passwordController.text.length < 8) {
      pErr = 'Пароль не короче 8 символов';
    } else if (passwordController.text != password2Controller.text) {
      pErr = 'Пароли не совпадают';
    }

    if (codeController.text.trim().isEmpty) {
      cErr = 'Введи код приглашения';
    }

    setState(() {
      usernameError = uErr;
      passwordError = pErr;
      codeError = cErr;
      generalError = null;
    });
    return uErr == null && pErr == null && cErr == null;
  }

  String _translateError(Map<String, dynamic> json) {
    final errcode = json['errcode']?.toString() ?? '';
    final error = json['error']?.toString() ?? '';
    final lower = error.toLowerCase();
    if (lower.contains('registration token')) {
      return 'Неверный код приглашения или он уже использован';
    }
    switch (errcode) {
      case 'M_USER_IN_USE':
        return 'Такой логин уже занят';
      case 'M_INVALID_USERNAME':
        return 'Недопустимый логин';
      case 'M_WEAK_PASSWORD':
        return 'Слишком простой пароль';
      case 'M_LIMIT_EXCEEDED':
        return 'Слишком много попыток, подожди минуту';
      case 'M_FORBIDDEN':
        return 'Регистрация на сервере выключена';
    }
    return error.isEmpty ? 'Не удалось зарегистрироваться ($errcode)' : error;
  }

  Future<void> register() async {
    if (loading || !_validate()) return;
    setState(() => loading = true);

    final username = _normalizeUsername(usernameController.text);
    final password = passwordController.text;
    final code = codeController.text.trim();

    try {
      final matrix = Matrix.of(context);
      final client = await matrix.getLoginClient();
      final homeserver = client.homeserver;
      if (homeserver == null) {
        throw 'Сервер не выбран. Вернись назад и попробуй ещё раз';
      }
      final base = homeserver.toString().replaceAll(RegExp(r'/+$'), '');
      final uri = Uri.parse('$base/_matrix/client/v3/register');

      final baseBody = <String, Object?>{
        'username': username,
        'password': password,
        'inhibit_login': true,
        'initial_device_display_name': PlatformInfos.appDisplayName,
      };

      Map<String, Object?>? auth;
      var registered = false;

      // Interactive auth: сервер сам говорит, какие шаги нужны
      // (код приглашения, затем m.login.dummy).
      for (var attempt = 0; attempt < 6 && !registered; attempt++) {
        final response = await client.httpClient.post(
          uri,
          headers: {'Content-Type': 'application/json'},
          body: jsonEncode({...baseBody, if (auth != null) 'auth': auth}),
        );
        final json =
            jsonDecode(utf8.decode(response.bodyBytes)) as Map<String, dynamic>;

        if (response.statusCode == 200) {
          registered = true;
          break;
        }

        final isChallenge =
            response.statusCode == 401 &&
            json['flows'] is List &&
            !json.containsKey('errcode');
        if (!isChallenge) {
          throw _translateError(json);
        }

        final session = json['session']?.toString();
        final completed = List<String>.from(json['completed'] as List? ?? []);
        String? next;
        for (final flow in json['flows'] as List) {
          final stages = List<String>.from((flow as Map)['stages'] as List);
          final remaining = stages.where((s) => !completed.contains(s));
          if (remaining.isNotEmpty) {
            next = remaining.first;
            break;
          }
        }
        if (next == 'm.login.registration_token') {
          auth = {'type': next, 'token': code, 'session': session};
        } else if (next == 'm.login.dummy') {
          auth = {'type': next, 'session': session};
        } else {
          throw 'Сервер требует неподдерживаемый шаг: $next';
        }
      }

      if (!registered) throw 'Не удалось завершить регистрацию';

      // Аккаунт создан — входим.
      await client.login(
        LoginType.mLoginPassword,
        identifier: AuthenticationUserIdentifier(user: username),
        password: password,
        initialDeviceDisplayName: PlatformInfos.appDisplayName,
      );
      // Имя, которое видят друзья и по которому ищут.
      final displayName = displayNameController.text.trim();
      if (displayName.isNotEmpty) {
        try {
          await client.setProfileField(client.userID!, 'displayname', {
            'displayname': displayName,
          });
        } catch (_) {
          // не страшно: имя можно поменять потом в настройках
        }
      }
      if (mounted) context.go('/rooms');
    } catch (e) {
      if (!mounted) return;
      setState(() => generalError = e.toString());
    } finally {
      if (mounted) setState(() => loading = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    return LoginScaffold(
      appBar: AppBar(
        leading: loading ? null : const Center(child: BackButton()),
        automaticallyImplyLeading: !loading,
        titleSpacing: !loading ? 0 : null,
        title: const Text('Регистрация'),
      ),
      body: AutofillGroup(
        child: ListView(
          padding: const EdgeInsets.symmetric(horizontal: 8),
          children: [
            const SizedBox(height: 8),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 24),
              child: Text(
                'Код приглашения тебе даёт тот, кто создал этот сервер.',
                textAlign: TextAlign.center,
                style: theme.textTheme.bodyMedium,
              ),
            ),
            const SizedBox(height: 16),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 24),
              child: TextField(
                readOnly: loading,
                autocorrect: false,
                controller: codeController,
                textInputAction: TextInputAction.next,
                decoration: InputDecoration(
                  prefixIcon: const Icon(Icons.vpn_key_outlined),
                  errorText: codeError,
                  errorStyle: const TextStyle(color: Colors.orange),
                  labelText: 'Код приглашения',
                ),
              ),
            ),
            const SizedBox(height: 16),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 24),
              child: TextField(
                readOnly: loading,
                controller: displayNameController,
                textInputAction: TextInputAction.next,
                textCapitalization: TextCapitalization.words,
                decoration: const InputDecoration(
                  prefixIcon: Icon(Icons.person_outline),
                  labelText: 'Ваше имя (его увидят друзья)',
                ),
              ),
            ),
            const SizedBox(height: 16),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 24),
              child: TextField(
                readOnly: loading,
                autocorrect: false,
                controller: usernameController,
                textInputAction: TextInputAction.next,
                autofillHints: loading ? null : [AutofillHints.newUsername],
                decoration: InputDecoration(
                  prefixIcon: const Icon(Icons.account_box_outlined),
                  errorText: usernameError,
                  errorStyle: const TextStyle(color: Colors.orange),
                  labelText: 'Логин (латиницей)',
                ),
              ),
            ),
            const SizedBox(height: 16),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 24),
              child: TextField(
                readOnly: loading,
                autocorrect: false,
                controller: passwordController,
                obscureText: !showPassword,
                textInputAction: TextInputAction.next,
                autofillHints: loading ? null : [AutofillHints.newPassword],
                decoration: InputDecoration(
                  prefixIcon: const Icon(Icons.lock_outlined),
                  errorText: passwordError,
                  errorStyle: const TextStyle(color: Colors.orange),
                  suffixIcon: IconButton(
                    onPressed: () => setState(() => showPassword = !showPassword),
                    icon: Icon(
                      showPassword
                          ? Icons.visibility_off_outlined
                          : Icons.visibility_outlined,
                    ),
                  ),
                  labelText: 'Пароль (от 8 символов)',
                ),
              ),
            ),
            const SizedBox(height: 16),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 24),
              child: TextField(
                readOnly: loading,
                autocorrect: false,
                controller: password2Controller,
                obscureText: !showPassword,
                textInputAction: TextInputAction.go,
                onSubmitted: (_) => register(),
                decoration: const InputDecoration(
                  prefixIcon: Icon(Icons.lock_outlined),
                  labelText: 'Повтори пароль',
                ),
              ),
            ),
            if (generalError != null) ...[
              const SizedBox(height: 16),
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: 24),
                child: Text(
                  generalError!,
                  textAlign: TextAlign.center,
                  style: const TextStyle(color: Colors.orange),
                ),
              ),
            ],
            const SizedBox(height: 16),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 24),
              child: ElevatedButton(
                style: ElevatedButton.styleFrom(
                  backgroundColor: theme.colorScheme.primary,
                  foregroundColor: theme.colorScheme.onPrimary,
                ),
                onPressed: loading ? null : register,
                child: loading
                    ? const LinearProgressIndicator()
                    : const Text('Зарегистрироваться'),
              ),
            ),
            const SizedBox(height: 16),
          ],
        ),
      ),
    );
  }
}
