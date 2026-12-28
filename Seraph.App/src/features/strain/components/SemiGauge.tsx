import React from 'react';
import { Canvas, Path, Skia } from '@shopify/react-native-skia';
import { useAppState } from '@react-native-community/hooks';
import { useTheme } from '../../../theme';
import { ARC_ZONES, ratioToSkiaDeg } from '../utils/trainingLoadUtils';

const SIZE = 100;
const CX = SIZE / 2;
const CY = SIZE / 2;
const R = 38;
const STROKE = 8;

function makeArc(startRatio: number, endRatio: number) {
  const startDeg = ratioToSkiaDeg(startRatio);
  const sweepDeg = ratioToSkiaDeg(endRatio) - startDeg;
  return Skia.PathBuilder.Make()
    .addArc({ x: CX - R, y: CY - R, width: R * 2, height: R * 2 }, startDeg, sweepDeg)
    .detach();
}

function makeNeedle(ratio: number) {
  const deg = ratioToSkiaDeg(ratio);
  const rad = (deg * Math.PI) / 180;
  return Skia.PathBuilder.Make()
    .moveTo(CX + 6 * Math.cos(rad), CY + 6 * Math.sin(rad))
    .lineTo(CX + (R - 4) * Math.cos(rad), CY + (R - 4) * Math.sin(rad))
    .detach();
}

interface Props {
  ratio: number;
}

export const SemiGauge: React.FC<Props> = ({ ratio }) => {
  useAppState();
  const { theme } = useTheme();
  const arcZones = ARC_ZONES(theme);

  return (
    <Canvas style={{ width: SIZE, height: SIZE / 2 + 8 }}>
      {arcZones.map(([s, e, color]) => (
        <Path
          key={color}
          path={makeArc(s, e)}
          color={color}
          style="stroke"
          strokeWidth={STROKE}
          strokeCap="butt"
        />
      ))}
      <Path
        path={makeNeedle(ratio)}
        color={theme.colors.text.primary}
        style="stroke"
        strokeWidth={2}
        strokeCap="round"
      />
    </Canvas>
  );
};
