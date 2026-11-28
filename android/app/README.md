# WASD 분석

휴대폰에서 YOLO26n 검출과 `object_detected_info.HazardPipeline`을 함께 실행하는 테스트 앱입니다.
Android Studio에서 상위 `android` 프로젝트를 열고 실행 구성 `app`을 선택하세요.
앱 ID는 `com.wasd.detection`입니다. 기존 녹화 앱은 `record` 모듈의 `com.wasd.viewer`입니다.

| 버튼 | 입력과 확인할 결과 |
|---|---|
| 샘플 테스트 | Python 저장소의 `example_window()`에 담긴 3프레임 검출값으로 후처리를 실행합니다. 기준 결과는 마지막 프레임의 사람 #1, 거리 1.92 m, TTC 1.42 s, `in_path`입니다. |
| 사진 분석 | 휴대폰에서 선택한 사진 한 장을 실제 모델로 분석해 검출 상자와 추적 결과를 표시합니다. TTC에는 여러 시점의 관측이 필요합니다. |
| UDP 수신 | ESP32의 CAM2 VGA JPEG 영상을 UDP 5000에서 받습니다. ESP32 수신 목적지를 화면에 표시된 휴대폰의 같은 Wi-Fi 또는 핫스팟 IPv4로 지정하세요. 녹화 앱에서 수신 중이라면 먼저 중지하세요. |

화면에 표시하는 방위는 영상 속 객체가 카메라 정면에서 벗어난 **상대 각도**입니다. 거리와 TTC는 추정치이며, 계산할 수 없는 값은 ‘—’로 표시합니다.

## 빌드와 Python 소스

PC에 Python 3.12가 필요합니다. `wasd.EM_Device`와 `object-detected-info`를 같은 상위 폴더에 두면 Gradle이 Python 패키지와 예제 한 개를 APK에 포함합니다. 이 앱에서 확인한 Python 저장소 리비전은 `122f83a`입니다. 다른 위치에 체크아웃했다면 `-PobjectDetectedInfoDir=/절대경로/object-detected-info`를 지정하세요. IDE에서 Python을 찾을 수 없으면 Gradle 속성 `detectionBuildPython`에 PC의 Python 3.12 실행 파일 경로를 지정할 수 있습니다.

```sh
./gradlew :app:assembleDebug
```

위 명령은 `android` 폴더에서 실행합니다. APK에는 ARM64 휴대폰과 x86_64 에뮬레이터용 런타임이 들어갑니다.

Android API 37 에뮬레이터에서 예제의 기준값, 갤러리 사진의 사람·버스 검출, CAM2 UDP 16프레임의 검출·추적을 확인했습니다. 실제 안경 카메라와 휴대폰의 처리 속도는 별도 측정이 필요합니다. 16 KiB 메모리 페이지를 사용하는 휴대폰에서는 현재 포함된 NumPy ARM64 라이브러리(4 KiB 정렬)의 로딩 호환성도 확인해야 합니다.

## Python 담당자와 확인할 사항

**이번 테스트를 위해 수정해야 할 Python 코드는 없습니다.** Kotlin이 기존 `process_detections`에 원본 픽셀 좌표의 `[x1, y1, x2, y2, confidence, class_id]`, 촬영 시각(초), 프레임 크기와 번호를 전달합니다. 실시간 분석에서는 같은 카메라 세션의 추적 상태를 유지합니다. APK는 NumPy를 포함하며, 추적기의 할당에는 원본이 제공하는 SciPy 미설치 시의 방식을 사용합니다.

거리와 TTC까지 비교 평가할 때는 담당자에게 아래 내용을 요청하세요.

> 현재 제공된 모델과 Python 코드로 휴대폰에서 검출·추적을 실행하고 있습니다. 안경 장착 높이, 하향각, 실제 수평 화각 또는 보정된 카메라 내부 파라미터를 공유해 주세요. 앱은 현재 기본값인 1.2 m, 5°, 70°를 사용합니다. 같은 조건에서 결과를 비교할 수 있도록 짧은 VGA 연속 프레임, 프레임별 촬영 시각, PC 기준 검출·추적 출력도 부탁드립니다. 기준 출력에 사용한 모델 버전과 SciPy 사용 여부를 함께 알려 주세요.

## 모델 재현 정보

앱의 `src/main/assets/yolo26n.onnx`는 제공된 `yolo26n.pt`에서 변환한 모델입니다. Ultralytics 8.4.40, CPU, ONNX opset 17, 고정 입력 1×3×256×320, FP32, `max_det=100`, `nms=False`, `simplify=False`로 내보냈습니다. Kotlin은 RGB 레터박스 입력을 0~1로 정규화하고, 출력 1×100×6에서 신뢰도 0.1 이상인 검출 상자를 원본 이미지 좌표로 되돌립니다.
