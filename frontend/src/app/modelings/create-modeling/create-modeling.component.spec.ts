import { of, Subject } from 'rxjs';
import { CreateModelingComponent } from './create-modeling.component';
import { ModelingsListComponent } from '../modelings-list/modelings-list.component';

describe('Modeling source retention', () => {
  function prepare() {
    const created = new Subject<any>();
    const dps = {
      configuration: {basePath: '/test'}, isAvailable: () => of(true),
      uploadFile: jasmine.createSpy().and.returnValue(of({}))
    };
    const http = {post: jasmine.createSpy().and.returnValue(of({samples: ['1']}))};
    const component = new CreateModelingComponent({createNewModeling: () => created} as any,
      dps as any, {initAnalysis: () => of(null)} as any, {} as any, {navigate: jasmine.createSpy()} as any, http as any);
    component.form.setValue({title: 'Title', description: 'Description'});
    component.syntaxModel = {} as any;
    component.schemaAnalysisComponent = {addSample: jasmine.createSpy()} as any;
    const file = Object.assign(new File(['[1]'], 'data.json'), {uid: '1'});
    component.uploadFile({file, onSuccess: jasmine.createSpy()});
    expect(http.post.calls.first().args[0]).toBe('/test/api/dps/files/preview');
    return {component, created, dps, file};
  }
  it('does not store a preview if creation fails', () => {
    const {component, created, dps} = prepare();
    component.onSubmit();
    created.error(new Error('Creation failed'));
    expect(dps.uploadFile).not.toHaveBeenCalled();
    expect(component.isValid()).toBeTrue();
  });
  it('only stores retained sources after successful model creation', () => {
    const {component, created, dps, file} = prepare();
    component.onSubmit();
    component.onSubmit();
    expect(dps.uploadFile).not.toHaveBeenCalled();
    created.next({id: 'saved'});
    expect(dps.uploadFile).toHaveBeenCalledTimes(1);
    expect(dps.uploadFile).toHaveBeenCalledWith(file, component.dataId);
  });
  it('does not store removed previews', () => {
    const {component, created, dps, file} = prepare();
    component.removeFile(file as any);
    component.onSubmit();
    created.next({id: 'saved'});
    expect(dps.uploadFile).not.toHaveBeenCalled();
  });
  it('shows how many other models still reference the source', () => {
    const first = {id: 'a', dataId: 'data'};
    const list = { modelings: [first, {id: 'b', dataId: 'data'}] };
    expect(ModelingsListComponent.prototype.deleteWarning.call(list, first)).toContain('files: 1');
  });
});
