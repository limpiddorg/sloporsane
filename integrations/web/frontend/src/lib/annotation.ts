// Store strokes in source pixels, independent of the editor's size and pixel density.
export type Point = readonly [number, number];
type Stroke = { readonly color: string; readonly width: number; readonly points: readonly Point[] };
export type Annotation = readonly Stroke[];

export function imagePoint(event: PointerEvent, canvas: HTMLCanvasElement): Point {
  const box = canvas.getBoundingClientRect();
  return [(event.clientX - box.left) * canvas.width / box.width,
          (event.clientY - box.top) * canvas.height / box.height];
}

export function drawStroke(context: CanvasRenderingContext2D, { color, width, points }: Stroke) {
  context.lineCap = context.lineJoin = 'round';
  context.lineWidth = width;
  context.strokeStyle = color;
  context.beginPath();
  context.moveTo(...points[0]);
  // A zero-length segment with round caps paints a dot for a single tap.
  for (const point of points) context.lineTo(...point);
  context.stroke();
}

export function redraw(context: CanvasRenderingContext2D, image: HTMLImageElement, strokes: Annotation) {
  const { width, height } = context.canvas;
  context.clearRect(0, 0, width, height);
  context.drawImage(image, 0, 0, width, height);
  for (const stroke of strokes) drawStroke(context, stroke);
}

export async function exportAnnotation(canvas: HTMLCanvasElement, filename: string): Promise<File> {
  const blob = await new Promise<Blob | null>(resolve => canvas.toBlob(resolve, 'image/png'));
  if (!blob?.size || blob.type !== 'image/png') throw new Error('Could not export the annotated image.');
  if (blob.size > 5 * 1024 * 1024) throw new Error('The annotated PNG exceeds 5 MiB. Try a smaller image.');
  const name = filename.split(/[\\/]/).at(-1)?.replace(/\.[^.]+$/, '').trim().slice(0, 236) || 'image';
  return new File([blob], `${name}-annotated.png`, { type: 'image/png' });
}
