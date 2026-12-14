/*
 * Copyright 2025 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.coda.palette.dynamiccolor;

import com.coda.palette.dynamiccolor.ColorSpec.SpecVersion;

/** A utility class to get the correct color spec for a given spec version. */
public final class ColorSpecs {

  private static final ColorSpec SPEC_2021 = new ColorSpec2021();

  public static final ColorSpec get() {
    return get(SpecVersion.SPEC_2021);
  }

  public static final ColorSpec get(SpecVersion specVersion) {
    return get(specVersion, false);
  }

  public static final ColorSpec get(SpecVersion specVersion, boolean isExtendedFidelity) {
    // 只保留 SPEC_2021：2025/2026 两档规范的实现已从本移植里删掉（约 120 KB）。
    // 请求别的版本就必须失败，不能静默返回 2021：那样调用方拿到的是"用 2021 算法算出来的
    // 2025 色板"，颜色是错的却没有任何信号。留 SpecVersion 枚举值是为了让不支持的请求
    // 能在编译期写出来、在运行期明确报错。
    if (specVersion != SpecVersion.SPEC_2021 || isExtendedFidelity) {
      throw new IllegalArgumentException(
          "specVersion "
              + specVersion
              + " (isExtendedFidelity="
              + isExtendedFidelity
              + ") is not supported in this build; only SPEC_2021 is available.");
    }
    return SPEC_2021;
  }

  private ColorSpecs() {}
}
