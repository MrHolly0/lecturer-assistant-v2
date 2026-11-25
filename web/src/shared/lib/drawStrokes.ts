export type Point = { x: number; y: number };
export type DrawAction = {
  color: string;
  size: number;
  relativeSize?: number;
  points: Point[];
  erase?: boolean;
};
export type LiveAnnotations = Record<string, DrawAction[]>;
export function drawStrokes(
  canvas: HTMLCanvasElement,
  actions: DrawAction[],
  width: number,
  height: number
) {
  const ctx = canvas.getContext("2d");
  if (!ctx) return;
  if (!width || !height) return;
  ctx.setTransform(1, 0, 0, 1, 0, 0);
  ctx.clearRect(0, 0, canvas.width, canvas.height);
  ctx.setTransform(canvas.width / width, 0, 0, canvas.height / height, 0, 0);
  for (const action of actions) {
    ctx.strokeStyle = action.color;
    ctx.lineWidth = action.relativeSize ? action.relativeSize * width : action.size;
    ctx.lineCap = "round";
    ctx.lineJoin = "round";
    ctx.globalCompositeOperation = action.erase ? "destination-out" : "source-over";
    ctx.beginPath();
    action.points.forEach((point, index) => {
      const x = point.x * width;
      const y = point.y * height;
      if (index === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    });
    ctx.stroke();
  }
  ctx.globalCompositeOperation = "source-over";
}
