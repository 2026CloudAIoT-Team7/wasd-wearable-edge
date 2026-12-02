# WASD Android 앱

Android Studio에서 이 폴더를 열고 목적에 맞는 실행 구성을 선택하세요.

| 실행 구성 | 휴대폰 앱 | 용도 |
|---|---|---|
| `wasd` | WASD | 안경 연결 상태 확인, 보행 위험 경고, 음성 목적지 및 경로 안내 |
| `app` | WASD 분석 | [객체 검출·추적과 ESP32 실시간 영상 MP4 녹화](app/README.md) |

두 앱은 CAM2 영상 수신 모듈 `camudp`와 `gradle/walking-app.gradle`의 공용 빌드 설정을 사용합니다. `wasd`는 `app`의 분석 코드와 리소스도 함께 사용합니다.

## WASD · 보행 안내

Android Studio에서 `wasd`를 실행하세요. 앱 ID는 `com.wasd.mobile`입니다.

1. **안경 연결 시작 → 안경 확인**에서 **장치 ID와 연결 키**를 눌러 안경과 같은 ID와 64자리 연결 키를 입력하세요. 음성 목적지를 사용하려면 여기에 OpenAI API 키도 입력하세요. 저장한 키는 Android Keystore로 암호화합니다.
2. **이 안경 사용**을 누르고 두 기기를 같은 2.4 GHz Wi-Fi 또는 휴대폰 핫스팟에 연결하세요. 새 안경에 Wi-Fi를 등록할 때는 **설정 → 안경 연결 관리 → 연결 정보**에서 Bluetooth 등록을 열 수 있습니다.
3. **안경 연결 시작**을 누르면 앱이 UDP 5000에서 영상 수신을 시작합니다. 로컬 네트워크 권한을 요청하면 허용하세요. **안경 확인**과 **안경 연결**의 캐릭터 자리에 480×640 세로 영상이 자동으로 나타납니다. 신호가 끊기면 캐릭터로 돌아갑니다. 연결 중에는 홈의 **WASD 선글라스** 카드를 눌러 영상을 다시 볼 수 있습니다.
4. 영상이 들어오면 보행 분석과 위험 경고가 자동으로 시작되고, **안경 확인**과 **안경 연결**에서 탐지된 객체의 박스가 표시됩니다. **보행 분석 중지**는 현재 영상에 적용되며, 영상이 끊겼다가 다시 들어오거나 앱을 다시 열면 분석이 자동으로 시작됩니다. **연결 상태 확인**에서는 카메라와 음성·안경 진동 연결을 각각 확인할 수 있습니다. 음성 목적지와 경로 안내에는 위치 권한이 필요합니다.

`./gradlew :wasd:assembleDebug`로 빌드하면 `wasd/build/outputs/apk/debug/wasd-debug.apk`가 생성됩니다. 다른 앱이 UDP 5000 또는 MQTT 8883을 사용 중이면 해당 앱의 수신을 먼저 중지하세요.

## WASD 분석 · 영상 분석과 녹화

Android Studio에서 `app`을 실행한 뒤 **UDP 수신 → 녹화 시작 → 녹화 중지**를 누르세요. 녹화 파일은 `Movies/WasdViewer`에 저장되며 **영상 테스트**에서 열 수 있습니다. [분석 앱 실행 안내](app/README.md)

두 앱은 S3가 UDP 5000으로 보내는 CAM2 JPEG를 수신합니다. 로컬 네트워크 권한을 요청하면 허용하세요. 공유기에서 클라이언트 격리가 켜져 있으면 기기 간 통신이 차단될 수 있습니다. [안경의 최초 Wi-Fi 등록](../glasses/README.md#최초-wi-fi-등록)

## 빌드·검증

Android Studio SDK Manager에서 SDK 37, NDK 28.2.13676358, CMake 3.22.1을 설치하세요.
Gradle JVM은 Android Studio에 포함된 JBR 25를 사용합니다. 두 앱의 Python 3.12 빌드 환경과 `object-detected-info` 설정은 [저장소의 빌드 안내](../README.md#android-앱-빌드)를 참고하세요.

```bash
./gradlew :app:assembleDebug :wasd:assembleDebug :app:testDebugUnitTest :camudp:testDebugUnitTest
```

분석 앱 APK는 `app/build/outputs/apk/debug/app-debug.apk`에, 보행 안내 앱 APK는 `wasd/build/outputs/apk/debug/wasd-debug.apk`에 생성됩니다.

C++ 재조립 코드는 Android 기기 없이도 검사할 수 있습니다.

```bash
cmake -S camudp/src/main/cpp -B /tmp/wasd-receiver-test
cmake --build /tmp/wasd-receiver-test
ctest --test-dir /tmp/wasd-receiver-test --output-on-failure
```
