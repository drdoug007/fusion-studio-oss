import assert from 'node:assert/strict';
import test from 'node:test';
import { boundedPreviewSize, previewJpeg } from '../src/mcpPreview.ts';

test('preview dimensions bound both axes while preserving source aspect', () => {
  assert.deepEqual(boundedPreviewSize(2704, 2624), [640, 621]);
  assert.deepEqual(boundedPreviewSize(2624, 2704), [621, 640]);
  assert.deepEqual(boundedPreviewSize(320, 240), [320, 240]);
  for (const size of [[0, 100], [100, 0], [NaN, 100], [100, Infinity]]) {
    assert.throws(() => boundedPreviewSize(...size));
  }
});
test('JPEG capture falls back in quality and rejects oversized or unsupported output', () => {
  const small = 'data:image/jpeg;base64,/9j/AP/Z';
  assert.equal(previewJpeg({ toDataURL: () => small }), '/9j/AP/Z');
  const huge = 'data:image/jpeg;base64,' + 'A'.repeat(512 * 1024 + 1);
  assert.equal(previewJpeg({ toDataURL: (_, quality) => quality > 0.65 ? huge : small }), '/9j/AP/Z');
  assert.throws(() => previewJpeg({ toDataURL: () => huge }));
  assert.throws(() => previewJpeg({ toDataURL: () => 'data:image/png;base64,abc' }));
});
